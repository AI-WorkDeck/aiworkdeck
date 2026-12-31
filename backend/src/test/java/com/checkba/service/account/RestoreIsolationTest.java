// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.account;

import com.checkba.config.RestoreIsolation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.config.ScheduledTaskHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** A server started on a restored copy answers nobody and starts nothing by itself (dev-board#2715). */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:restore-isolation;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "security.local-mode=false", "security.admin.allow-all-users=false", "security.awdk-login-enabled=true",
        "security.platform-key-secret=synthetic-test-value", "account.restore.isolated=true"
})
@AutoConfigureMockMvc
@ActiveProfiles("desktop")
class RestoreIsolationTest {
    @Autowired MockMvc web;
    @Autowired ApplicationContext context;

    @TempDir static Path outside;

    @DynamicPropertySource
    static void ledger(DynamicPropertyRegistry registry) { registry.add("account.deletion.ledger-file", () -> outside.resolve("closures.jsonl").toString()); }

    @Test
    void everyRequestIsTurnedAway() throws Exception {
        web.perform(get("/api/health/ready")).andExpect(status().isServiceUnavailable());
        web.perform(post("/api/auth/login")).andExpect(status().isServiceUnavailable());
        web.perform(get("/git/1/info/refs")).andExpect(status().isServiceUnavailable());
    }

    /** The answer clients recognise as maintenance, never as an expired sign-in (dev-board#3198). */
    @Test
    void theAnswerSaysMaintenance() throws Exception {
        var reply = web.perform(get("/api/auth/me")).andExpect(status().isServiceUnavailable()).andReturn().getResponse();
        assertTrue(com.checkba.service.ServerMaintenance.in(reply.getStatus(), reply.getContentAsString(java.nio.charset.StandardCharsets.UTF_8)));
        assertTrue(reply.getContentType().startsWith("application/json"));
        assertEquals("60", reply.getHeader("Retry-After"));
        assertEquals("no-store", reply.getHeader("Cache-Control"));
    }

    @Test
    void nothingRunsOnASchedule() {
        assertTrue(context.getBeansOfType(ScheduledTaskHolder.class).values().stream().allMatch(holder -> holder.getScheduledTasks().isEmpty()));
        assertNotNull(context.getBean(TaskScheduler.class));
    }

    /** The names deploy/cloud/env.example and deploy/case/env.example give. A wrong one would be ignored without a word. */
    @Test
    void theVariablesInTheDeploymentFilesAreTheOnesRead() {
        var variables = new SystemEnvironmentPropertySource("systemEnvironment", Map.of("ACCOUNT_DELETION_EXECUTION_ENABLED", "true",
                "ACCOUNT_DELETION_LEDGER_FILE", "/a", "ACCOUNT_DELETION_BACKUP_LIST", "/b", "ACCOUNT_RESTORE_ISOLATED", "true"));
        var read = new Binder(ConfigurationPropertySources.from(variables)).bind("account.deletion", AccountDeletionExecutionProperties.class).get();
        assertTrue(read.isExecutionEnabled());
        assertEquals("/a", read.getLedgerFile());
        assertEquals("/b", read.getBackupList());
        assertEquals("true", variables.getProperty(RestoreIsolation.PROPERTY));
    }
}
