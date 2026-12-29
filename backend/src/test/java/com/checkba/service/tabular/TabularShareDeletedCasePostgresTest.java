// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.tabular;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** The same cases on a temporary PostgreSQL cluster (random port, own directory); skipped where no PostgreSQL is installed. */
@EnabledIf("pgBinAvailable")
@DisplayName("Share links of a deleted case on real PostgreSQL")
public class TabularShareDeletedCasePostgresTest extends TabularShareDeletedCaseTest {

    private static Path pgBin;
    private static int port;

    static boolean pgBinAvailable() {
        return findPgBin() != null;
    }

    private static Path findPgBin() {
        List<Path> candidates = new ArrayList<>();
        String env = System.getenv("PG_BIN");
        if (env != null && !env.isBlank()) candidates.add(Paths.get(env));
        candidates.add(Paths.get("/opt/homebrew/opt/postgresql@17/bin"));
        candidates.add(Paths.get("/usr/local/opt/postgresql@17/bin"));
        Path lib = Paths.get("/usr/lib/postgresql");
        if (Files.isDirectory(lib)) {
            try (var versions = Files.list(lib)) {
                versions.sorted(java.util.Comparator.reverseOrder()).forEach(v -> candidates.add(v.resolve("bin")));
            } catch (IOException ignored) {
                // fall through to the other candidates
            }
        }
        for (Path c : candidates) {
            if (Files.isExecutable(c.resolve("initdb")) && Files.isExecutable(c.resolve("pg_ctl"))) return c;
        }
        return null;
    }

    private static synchronized void startCluster() throws Exception {
        if (pgBin != null) return;
        Path bin = findPgBin();
        Path data = Files.createTempDirectory("awd-pg-share");
        try (ServerSocket s = new ServerSocket(0)) {
            port = s.getLocalPort();
        }
        run(bin.resolve("initdb").toString(), "-D", data.toString(), "-U", "awd", "--auth=trust", "-E", "UTF8", "--locale=C");
        run(bin.resolve("pg_ctl").toString(), "-D", data.toString(), "-w", "-l", data.resolve("pg.log").toString(),
                "-o", "-p " + port + " -h 127.0.0.1 -k " + data + " -c fsync=off", "start");
        run(bin.resolve("createdb").toString(), "-h", "127.0.0.1", "-p", String.valueOf(port), "-U", "awd", "awd");
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try {
                run(bin.resolve("pg_ctl").toString(), "-D", data.toString(), "-m", "immediate", "-w", "stop");
            } catch (Exception ignored) {
                // best effort at JVM exit
            }
        }));
        pgBin = bin;
    }

    private static void run(String... cmd) throws Exception {
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes());
        if (!p.waitFor(120, TimeUnit.SECONDS) || p.exitValue() != 0) {
            throw new IllegalStateException(String.join(" ", cmd) + " failed: " + out);
        }
    }

    @DynamicPropertySource
    public static void postgres(DynamicPropertyRegistry registry) throws Exception {
        startCluster();
        registry.add("spring.datasource.url", () -> "jdbc:postgresql://127.0.0.1:" + port + "/awd");
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.datasource.username", () -> "awd");
        registry.add("spring.datasource.password", () -> "");
        registry.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
    }
}
