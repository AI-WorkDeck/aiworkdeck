// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service;

import com.checkba.service.task.ProjectTaskServicePostgresTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.ReflectionTestUtils;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** 同一套用例跑在真正的 PostgreSQL 上：行锁和并发提交的行为以它为准（dev-board#3020）。 */
@EnabledIf("com.checkba.service.task.ProjectTaskServicePostgresTest#pgBinAvailable")
class ProjectDeleteCleanupPostgresTest extends ProjectDeleteCleanupTest {
    @DynamicPropertySource
    static void postgres(DynamicPropertyRegistry registry) throws Exception { ProjectTaskServicePostgresTest.postgres(registry); }

    /** 删向量的条件由向量库换成 SQL：用它自己的转换，在同样的 json 列上真跑一遍（这台库没有 vector 扩展，表里只留元数据）。 */
    @Test void theVectorConditionPicksOnlyThisCaseInSql() throws Exception {
        var type = Class.forName("dev.langchain4j.store.embedding.pgvector.JSONFilterMapper");
        var make = type.getDeclaredConstructor(String.class);
        make.setAccessible(true);
        String where = ReflectionTestUtils.invokeMethod(make.newInstance("metadata"), "map", ProjectCleanupService.vectorsOf(7L));

        List<String> left = jdbc.execute((Connection c) -> {
            try (var sql = c.createStatement()) {
                sql.execute("create temporary table vector_rows (name text, metadata json)");
                sql.execute("""
                        insert into vector_rows values
                          ('case', '{"projectId":"7","scope":"project"}'), ('no scope', '{"projectId":"7"}'),
                          ('personal', '{"projectId":"7","scope":"user"}'), ('other case', '{"projectId":"8","scope":"project"}'),
                          ('longer number', '{"projectId":"77"}'), ('no case', '{"scope":"project"}'), ('nothing', null)""");
                sql.execute("delete from vector_rows where " + where);
                List<String> names = new ArrayList<>();
                try (var rows = sql.executeQuery("select name from vector_rows")) { while (rows.next()) names.add(rows.getString(1)); }
                sql.execute("drop table vector_rows");
                return names;
            }
        });

        assertEquals(Set.of("personal", "other case", "longer number", "no case", "nothing"), Set.copyOf(left), where);
    }
}
