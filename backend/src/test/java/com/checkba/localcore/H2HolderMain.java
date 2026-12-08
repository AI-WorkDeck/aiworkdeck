// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.localcore;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;

/** Second JVM for DesktopDatabaseLockGuardTest: holds the H2 file like a running backend. */
public final class H2HolderMain {
    public static void main(String[] args) throws Exception {
        String url = args[0];
        long releaseAfterMs = Long.parseLong(args[1]);
        Path base = Path.of(url.substring("jdbc:h2:file:".length()).split(";", -1)[0]);
        Connection connection = DriverManager.getConnection(url, "sa", "");
        connection.createStatement().execute("insert into t values (1)"); // auto-commit
        // Like Spring's shutdown on SIGTERM: close the database, then leave a marker.
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try {
                connection.close();
                Files.writeString(Path.of(base + ".closed"), "closed");
            } catch (Exception ignored) { }
        }));
        System.out.println("ready");
        System.out.flush();
        Thread.sleep(releaseAfterMs < 0 ? 600_000 : releaseAfterMs);
        System.exit(0);
    }
}
