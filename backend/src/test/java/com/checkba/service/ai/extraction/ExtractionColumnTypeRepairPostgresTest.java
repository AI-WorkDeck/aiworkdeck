// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.extraction;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.postgresql.ds.PGSimpleDataSource;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * dev-board#2908：0.96.0 建的库里 {@code extraction_run.columns_json} 与 {@code extraction_file.column_ids}
 * 是 {@code character varying(2048)}，之后实体改成 TEXT，但 ddl-auto: update 不改已有列的类型，超过 2048 字的
 * 列 id 清单在 PostgreSQL 上报 22001。本类在一个临时 PostgreSQL 集群上验证启动修复把两列改成 text、
 * 已是 text 时什么也不做、表还不存在时也什么都不做。集群的起停与跳过条件照
 * ProjectConversationSummaryQueryPostgresTest：找不到 PostgreSQL 二进制时整类跳过（可用 PG_BIN 指定）。
 */
@EnabledIf("pgBinAvailable")
@DisplayName("Extraction column-id fields widen to text on real PostgreSQL (dev-board#2908)")
class ExtractionColumnTypeRepairPostgresTest {

    private static Path bin;
    private static Path data;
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

    @BeforeAll
    static void startCluster() throws Exception {
        bin = findPgBin();
        data = Files.createTempDirectory("awd-pg-2908");
        try (ServerSocket s = new ServerSocket(0)) {
            port = s.getLocalPort();
        }
        run(bin.resolve("initdb").toString(), "-D", data.toString(), "-U", "awd", "--auth=trust", "-E", "UTF8", "--locale=C");
        run(bin.resolve("pg_ctl").toString(), "-D", data.toString(), "-w", "-l", data.resolve("pg.log").toString(),
                "-o", "-p " + port + " -h 127.0.0.1 -k " + data + " -c fsync=off", "start");
        run(bin.resolve("createdb").toString(), "-h", "127.0.0.1", "-p", String.valueOf(port), "-U", "awd", "awd");
    }

    @AfterAll
    static void stopCluster() throws Exception {
        if (bin != null && data != null) run(bin.resolve("pg_ctl").toString(), "-D", data.toString(), "-m", "immediate", "-w", "stop");
    }

    private static void run(String... cmd) throws Exception {
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes());
        if (!p.waitFor(120, TimeUnit.SECONDS) || p.exitValue() != 0) {
            throw new IllegalStateException(String.join(" ", cmd) + " failed: " + out);
        }
    }

    private static PGSimpleDataSource dataSource() {
        PGSimpleDataSource ds = new PGSimpleDataSource();
        ds.setUrl("jdbc:postgresql://127.0.0.1:" + port + "/awd");
        ds.setUser("awd");
        return ds;
    }

    private static String typeOf(Connection c, String table, String column) throws Exception {
        try (PreparedStatement ps = c.prepareStatement("select data_type from information_schema.columns "
                + "where table_schema = current_schema() and table_name = ? and column_name = ?")) {
            ps.setString(1, table);
            ps.setString(2, column);
            try (ResultSet r = ps.executeQuery()) {
                return r.next() ? r.getString(1) : null;
            }
        }
    }

    @Test
    void upgradedVarcharColumnsBecomeTextAndHoldALongColumnIdList() throws Exception {
        PGSimpleDataSource ds = dataSource();
        ExtractionColumnTypeRepair repair = new ExtractionColumnTypeRepair(ds);
        assertEquals(List.of(), repair.repair(), "no tables yet: nothing to do");

        // the shape Hibernate left on a database first created by 0.96.0
        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            st.execute("create table extraction_run (id varchar(26) primary key, columns_json varchar(2048))");
            st.execute("create table extraction_file (id bigserial primary key, run_id varchar(26) not null, column_ids varchar(2048))");
        }
        String join = "c".repeat(64) + ("," + "c".repeat(64)).repeat(49);
        assertEquals(3249, join.length());

        List<String> widened = repair.repair();

        try (Connection c = ds.getConnection()) {
            try (PreparedStatement ps = c.prepareStatement("insert into extraction_run (id, columns_json) values (?, ?)")) {
                ps.setString(1, "01RUN");
                ps.setString(2, join);
                ps.executeUpdate();
            }
            try (PreparedStatement ps = c.prepareStatement("insert into extraction_file (run_id, column_ids) values (?, ?)")) {
                ps.setString(1, "01RUN");
                ps.setString(2, join);
                ps.executeUpdate();
            }
            try (Statement st = c.createStatement();
                 ResultSet r = st.executeQuery("select length(r.columns_json), length(f.column_ids) "
                         + "from extraction_run r join extraction_file f on f.run_id = r.id")) {
                r.next();
                assertEquals(3249, r.getInt(1));
                assertEquals(3249, r.getInt(2));
            }
            assertEquals("text", typeOf(c, "extraction_run", "columns_json"));
            assertEquals("text", typeOf(c, "extraction_file", "column_ids"));
            assertEquals("NO", nullable(c, "extraction_file", "run_id"), "other columns keep their constraints");
        }
        assertEquals(List.of("extraction_run.columns_json", "extraction_file.column_ids"), widened);
        assertEquals(List.of(), repair.repair(), "already text: the second pass changes nothing");
    }

    private static String nullable(Connection c, String table, String column) throws Exception {
        try (PreparedStatement ps = c.prepareStatement("select is_nullable from information_schema.columns "
                + "where table_schema = current_schema() and table_name = ? and column_name = ?")) {
            ps.setString(1, table);
            ps.setString(2, column);
            try (ResultSet r = ps.executeQuery()) {
                return r.next() ? r.getString(1) : null;
            }
        }
    }
}
