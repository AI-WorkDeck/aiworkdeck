// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.repository;

import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import java.sql.DriverManager;

/** Dedicated disposable PG14 database; CI supplies a localhost service, never a production URL. */
@EnabledIfSystemProperty(named = "awd.test.pg14.url", matches = "jdbc:postgresql://127\\.0\\.0\\.1:[0-9]+/awd_transcript_test")
class TranscriptSourcePostgres14Test extends TranscriptSourceDatabaseTest {
    @DynamicPropertySource static void database(DynamicPropertyRegistry properties) throws Exception {
        String url = System.getProperty("awd.test.pg14.url");
        if (url == null || !url.matches("jdbc:postgresql://127\\.0\\.0\\.1:[0-9]+/awd_transcript_test"))
            throw new IllegalArgumentException("A disposable loopback test database is required");
        try (var connection = DriverManager.getConnection(url, "awd", ""); var query = connection.createStatement();
             var result = query.executeQuery("show server_version_num")) {
            result.next(); int version = Integer.parseInt(result.getString(1));
            if (version < 140000 || version >= 150000) throw new AssertionError("PostgreSQL 14 required, got " + version);
        }
        MeetingOriginalOldSchema.create(url, "org.postgresql.Driver", "org.hibernate.dialect.PostgreSQLDialect", "awd");
        properties.add("spring.datasource.url", () -> url);
        properties.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        properties.add("spring.datasource.username", () -> "awd"); properties.add("spring.datasource.password", () -> "");
        properties.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
    }
}
