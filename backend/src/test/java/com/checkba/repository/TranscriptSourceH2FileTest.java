// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.repository;

import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import java.nio.file.Files;
import java.nio.file.Path;

class TranscriptSourceH2FileTest extends TranscriptSourceDatabaseTest {
    @DynamicPropertySource static void database(DynamicPropertyRegistry properties) throws Exception {
        Path root = Path.of("target", "transcript-source-tests").toAbsolutePath(); Files.createDirectories(root);
        Path folder = Files.createTempDirectory(root, "old-h2-");
        String url = "jdbc:h2:file:" + folder.resolve("local") + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;NON_KEYWORDS=VALUE;AUTO_SERVER=FALSE;OPTIMIZE_REUSE_RESULTS=FALSE;WRITE_DELAY=100";
        MeetingOriginalOldSchema.create(url, "org.h2.Driver", "org.hibernate.dialect.H2Dialect", "sa");
        if (!Files.isRegularFile(folder.resolve("local.mv.db"))) throw new AssertionError("File database was not created");
        properties.add("spring.datasource.url", () -> url);
        properties.add("spring.datasource.driver-class-name", () -> "org.h2.Driver");
        properties.add("spring.datasource.username", () -> "sa"); properties.add("spring.datasource.password", () -> "");
        properties.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.H2Dialect");
    }
}
