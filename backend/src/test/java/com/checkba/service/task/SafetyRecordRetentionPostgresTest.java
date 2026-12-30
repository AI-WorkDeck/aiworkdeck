// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.task;

import com.checkba.service.SafetyRecordRetentionTest;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.sql.DriverManager;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Supplier;

/** 同样的用例跑在真 PostgreSQL 上；没有 PostgreSQL 二进制时跳过。 */
@EnabledIf("com.checkba.service.task.ProjectTaskServicePostgresTest#pgBinAvailable")
public class SafetyRecordRetentionPostgresTest extends SafetyRecordRetentionTest {

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws Exception {
        ownDatabase(registry, "safety184");
    }

    /** 用 {@link ProjectTaskServicePostgresTest} 起的临时集群，但各用各的库，不与别的测试共表。 */
    public static void ownDatabase(DynamicPropertyRegistry registry, String name) throws Exception {
        Map<String, Supplier<Object>> shared = new HashMap<>();
        ProjectTaskServicePostgresTest.postgres(shared::put);
        String url = String.valueOf(shared.get("spring.datasource.url").get());
        try (var connection = DriverManager.getConnection(url, "awd", ""); var statement = connection.createStatement()) {
            statement.execute("drop database if exists " + name);
            statement.execute("create database " + name);
        }
        shared.forEach(registry::add);
        registry.add("spring.datasource.url", () -> url.substring(0, url.lastIndexOf('/') + 1) + name);
    }
}
