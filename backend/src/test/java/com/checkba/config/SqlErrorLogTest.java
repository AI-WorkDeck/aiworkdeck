// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.config;

import ch.qos.logback.classic.Level;
import com.checkba.model.entity.User;
import com.checkba.repository.UserRepository;
import com.checkba.util.CapturedLogs;
import org.hibernate.engine.jdbc.spi.SqlExceptionHelper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.context.TestPropertySource;

import java.sql.SQLException;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 数据库报错：错误码与 SQLState 照记，数据库原话（带字段的值）不进日志。用随包 application.yml 的日志级别。 */
@DataJpaTest(showSql = false)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:sql-error-log-test;MODE=PostgreSQL;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver", "spring.datasource.username=sa", "spring.datasource.password=",
        "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect", "spring.jpa.hibernate.ddl-auto=create-drop"
})
@Import(SqlErrorCodeLogFilter.class)
class SqlErrorLogTest {

    @Autowired
    UserRepository users;

    private static User user() {
        User u = new User();
        u.setUsername(CapturedLogs.ENGLISH);
        u.setDisplayName(CapturedLogs.MARK);
        u.setPassword("x");
        u.setRole("USER");
        return u;
    }

    @Test
    void aConstraintViolationLogsItsCodeAndNoValue() {
        users.saveAndFlush(user());
        try (CapturedLogs logs = new CapturedLogs("ROOT", Level.INFO)) {
            var e = assertThrows(DataIntegrityViolationException.class, () -> users.saveAndFlush(user()));
            assertTrue(String.valueOf(e.getMessage()).contains(CapturedLogs.ENGLISH), "the database does quote the value: " + e.getMessage());
            logs.assertClean("WARN org.hibernate.engine.jdbc.spi.SqlExceptionHelper SQL Error: 23505, SQLState: 23505");
        }
    }

    /** PostgreSQL 的原话：Detail 一行就是字段的值。 */
    @Test
    void aPostgresStyleErrorLogsItsCodeAndNoValue() {
        try (CapturedLogs logs = new CapturedLogs("ROOT", Level.INFO)) {
            new SqlExceptionHelper(false).convert(new SQLException("ERROR: duplicate key value violates unique constraint \"uk_phone\"\n"
                    + "  Detail: Key (phone)=(" + CapturedLogs.MARK + ") already exists.", "23505", 0), "could not execute statement");
            logs.assertClean("SQL Error: 0, SQLState: 23505");
        }
    }
}
