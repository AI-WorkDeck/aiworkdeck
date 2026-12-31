// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.testsupport;

import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Who is waiting for a lock, for tests that poll until somebody does. H2 builds this list from live sessions and throws a
 * NullPointerException of its own when one of them ends meanwhile; that look counts as "nobody yet".
 */
public final class H2Sessions {
    private H2Sessions() { }

    public static long blocked(JdbcTemplate jdbc) {
        return count(jdbc, "blocker_id is not null");
    }

    public static long blockedBy(JdbcTemplate jdbc, long session) {
        return count(jdbc, "blocker_id = " + session);
    }

    private static long count(JdbcTemplate jdbc, String which) {
        try {
            return jdbc.queryForObject("select count(*) from information_schema.sessions where " + which, Long.class);
        } catch (DataAccessException e) {
            if (String.valueOf(e.getMessage()).contains("NullPointerException")) return 0;
            throw e;
        }
    }
}
