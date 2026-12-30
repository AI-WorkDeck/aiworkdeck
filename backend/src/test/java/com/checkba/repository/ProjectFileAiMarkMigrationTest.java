// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.repository;

import com.checkba.model.entity.ProjectFile;
import com.checkba.model.entity.RememberedAiMark;
import com.checkba.service.ProjectFileAccessService;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceTransactionManagerAutoConfiguration;
import org.springframework.boot.autoconfigure.orm.jpa.HibernateJpaAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;

import java.sql.Connection;
import java.sql.Statement;

import static org.junit.jupiter.api.Assertions.*;

/** dev-board#2801: a database written by a version without the mark opens, its files stay readable, and the mark can be set. */
class ProjectFileAiMarkMigrationTest {
    @EntityScan(basePackageClasses = ProjectFile.class)
    @EnableJpaRepositories(basePackageClasses = ProjectFileRepository.class)
    static class Database {}

    @Test
    void anOlderDatabaseGetsTheMarkWithoutChangingItsFiles() throws Exception {
        JdbcDataSource data = new JdbcDataSource();
        data.setURL("jdbc:h2:mem:ai-mark-migration;MODE=PostgreSQL;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1");
        data.setUser("sa");
        ApplicationContextRunner app = new ApplicationContextRunner()
                .withBean(javax.sql.DataSource.class, () -> data)
                .withConfiguration(AutoConfigurations.of(DataSourceAutoConfiguration.class,
                        DataSourceTransactionManagerAutoConfiguration.class, HibernateJpaAutoConfiguration.class))
                .withUserConfiguration(Database.class)
                .withPropertyValues("spring.jpa.database-platform=org.hibernate.dialect.H2Dialect",
                        "spring.jpa.hibernate.ddl-auto=update");
        Long[] id = new Long[1];
        app.run(context -> {
            ProjectFile f = new ProjectFile();
            f.setProjectId(1L); f.setUserId(1L); f.setIsFolder(false); f.setSortOrder(0); f.setName("a.docx"); f.setFilePath("projects/1/a.docx");
            id[0] = context.getBean(ProjectFileRepository.class).save(f).getId();
        });
        // Back to the tables as the earlier version left them
        try (Connection connection = data.getConnection(); Statement sql = connection.createStatement()) {
            for (String column : new String[]{"ai_blocked", "ai_blocked_at", "ai_redacted_file_id", "ai_block_guessed", "ai_block_restored"}) {
                sql.execute("alter table project_file drop column " + column);
            }
            sql.execute("drop table remembered_ai_mark");
        }
        app.run(context -> {
            assertNull(context.getStartupFailure());
            ProjectFileRepository files = context.getBean(ProjectFileRepository.class);
            ProjectFile old = files.findById(id[0]).orElseThrow();
            assertNull(old.getAiBlocked());
            assertTrue(ProjectFileAccessService.canAiRead(old));
            assertEquals(1, files.updateAiBlock(id[0], true, null, null, null, false));
            old.setFileSize(5L); files.save(old);
            assertFalse(ProjectFileAccessService.canAiRead(files.findById(id[0]).orElseThrow()));
            assertEquals(1, files.markAiBlockRestored(id[0])); // dev-board#2801: the restored words survive a save of the row
            old.setFileSize(6L); files.save(old);
            assertEquals(Boolean.TRUE, files.findById(id[0]).orElseThrow().getAiBlockRestored());
            RememberedAiMark mark = new RememberedAiMark();
            mark.setProjectId(1L); mark.setFilePath("projects/1/a.docx");
            context.getBean(RememberedAiMarkRepository.class).save(mark);
            assertEquals(1, context.getBean(RememberedAiMarkRepository.class).findByProjectId(1L).size());
        });
    }
}
