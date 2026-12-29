// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.assistant;

import com.checkba.service.task.ProjectTaskServicePostgresTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** Same checks on a new local cluster; PG_BIN selects PostgreSQL 14 for the cloud acceptance run. */
@EnabledIf("com.checkba.service.task.ProjectTaskServicePostgresTest#pgBinAvailable")
class AssistantAreaPostgresTest extends AssistantAreaTest {
    @DynamicPropertySource
    static void postgres(DynamicPropertyRegistry registry) throws Exception {
        ProjectTaskServicePostgresTest.postgres(registry);
    }

    @Test
    void firstVisitsInTwoIndependentJvmsShareOneDefaultAndWorkspace() throws Exception {
        Path root = Path.of("target", "assistant-process-tests").toAbsolutePath();
        Files.createDirectories(root);
        Path output = Files.createTempDirectory(root, "case-");
        String url;
        try (var connection = jdbc.getDataSource().getConnection()) {
            url = connection.getMetaData().getURL();
        }
        CountDownLatch ready = new CountDownLatch(2);
        List<Process> children = new ArrayList<>();
        List<Future<?>> logs = new ArrayList<>();
        var readers = Executors.newFixedThreadPool(2);
        try {
            inTx(() -> {
                users.lockStorageOwner(alice).orElseThrow();
                for (int n = 0; n < 2; n++) {
                    int index = n;
                    try {
                        var child = new ProcessBuilder(
                                Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-Xmx512m",
                                "-Djava.io.tmpdir=" + System.getProperty("java.io.tmpdir"),
                                "-Duser.home=" + System.getProperty("user.home"),
                                "-cp", System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                                AssistantCreationProcess.class.getName(), url, alice.toString(),
                                output.resolve(index + ".result").toString()).redirectErrorStream(true).start();
                        children.add(child);
                        Files.writeString(output.resolve(index + ".pid"), Long.toString(child.pid()));
                        logs.add(readers.submit(() -> {
                            try (var input = new BufferedReader(new InputStreamReader(child.getInputStream(), StandardCharsets.UTF_8));
                                 var log = Files.newBufferedWriter(output.resolve(index + ".log"))) {
                                String line;
                                while ((line = input.readLine()) != null) {
                                    log.write(line);
                                    log.newLine();
                                    if ("ASSISTANT_PROCESS_READY".equals(line)) ready.countDown();
                                }
                            } catch (java.io.IOException e) {
                                throw new java.io.UncheckedIOException(e);
                            }
                        }));
                    } catch (java.io.IOException e) {
                        throw new java.io.UncheckedIOException(e);
                    }
                }
                try {
                    assertTrue(ready.await(60, TimeUnit.SECONDS), "Both child JVMs must read the empty database; logs: " + output);
                    for (Process child : children) {
                        child.getOutputStream().write('\n');
                        child.getOutputStream().flush();
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(e);
                } catch (java.io.IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
                return null; // Commit releases the database owner lock for the two different JVMs.
            });
            for (Process child : children) {
                assertTrue(child.waitFor(60, TimeUnit.SECONDS), "Child did not finish; logs: " + output);
                assertEquals(0, child.exitValue(), "Child failed; logs: " + output);
            }
            for (Future<?> log : logs) log.get(20, TimeUnit.SECONDS);
            assertEquals(Files.readString(output.resolve("0.result")), Files.readString(output.resolve("1.result")));
            assertEquals(1, assistantRows.findByUserIdAndDeletedFalseOrderByIsDefaultDescIdAsc(alice).size());
            assertEquals(1, projects.findByUserIdOrderByCreatedAtDesc(alice).size());
        } finally {
            for (Process child : children) {
                if (child.isAlive()) {
                    child.destroy();
                    if (!child.waitFor(5, TimeUnit.SECONDS)) child.destroyForcibly().waitFor();
                }
            }
            readers.shutdownNow();
            assertTrue(readers.awaitTermination(20, TimeUnit.SECONDS));
        }
    }
}
