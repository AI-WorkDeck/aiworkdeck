// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.account;

import com.checkba.service.task.SafetyRecordRetentionPostgresTest;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The same on PostgreSQL, with a dump as the servers make one. */
@EnabledIf("com.checkba.service.task.ProjectTaskServicePostgresTest#pgBinAvailable")
class AccountRestoreReplayPostgresTest extends AccountRestoreReplayTest {
    @DynamicPropertySource
    static void postgres(DynamicPropertyRegistry registry) throws Exception { SafetyRecordRetentionPostgresTest.ownDatabase(registry, "restore_replay"); }

    @Override
    protected Path snapshot() throws Exception {
        Path copy = Files.createTempFile(outside, "copy", ".sql");
        run("pg_dump", "--clean", "--if-exists", "-f", copy.toString());
        return copy;
    }

    @Override
    protected void restore(Path copy) throws Exception { run("psql", "-q", "-v", "ON_ERROR_STOP=1", "-f", copy.toString()); }

    private void run(String tool, String... args) throws Exception {
        String bin = jdbc.queryForObject("select setting from pg_config where name = 'BINDIR'", String.class);
        String url = jdbc.execute((java.sql.Connection c) -> c.getMetaData().getURL());
        URI database = URI.create(url.substring("jdbc:".length()));
        List<String> command = new java.util.ArrayList<>(List.of(bin + "/" + tool, "-h", "127.0.0.1", "-p",
                String.valueOf(database.getPort()), "-U", "awd", "-d", database.getPath().substring(1)));
        command.addAll(List.of(args));
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes());
        assertEquals(0, process.waitFor(), output);
    }
}
