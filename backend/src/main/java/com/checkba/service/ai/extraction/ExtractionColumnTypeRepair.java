// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.extraction;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 启动期把抽取运行的列 id 字段改成 TEXT（dev-board#2908）。
 *
 * <p>0.96.0 建表时 {@code extraction_run.columns_json} 与 {@code extraction_file.column_ids} 是
 * {@code length = 2048}；0.97.0 起实体改成 {@code columnDefinition = "TEXT"}（50 列 × 64 位 id 连起来最长 3249 字），
 * 但 ddl-auto: update 只加列、不改已有列的类型，于是升级来的库仍是 {@code character varying(2048)}，
 * 新装的库才是 TEXT。超过 2048 字的运行在 PostgreSQL / H2 / MySQL 上都会在落库时报「值太长」（22001），
 * 用户看到的是「服务器内部错误」。本仓没有 SQL 迁移框架，所以照启动期对账的成例在这里补。
 *
 * <p>只在列仍是有长度上限的 varchar 时改；已是 TEXT（新装库或已修过）或表还不存在时什么都不做，所以每次启动都可以跑。
 * PostgreSQL 上 varchar → text 不重写表，只短暂持有表锁；为了不在多实例部署里卡住启动，设了锁等待上限，
 * 等不到就记 ERROR、照常启动，下次启动再改。
 */
@Component
@Slf4j
public class ExtractionColumnTypeRepair {

    /** 表名、列名都是常量，不是外部输入。 */
    private static final String[][] COLUMNS = {
            {"extraction_run", "columns_json"},
            {"extraction_file", "column_ids"},
    };

    /** 小于它的 varchar 长度算「有上限」，要改；MySQL TEXT 的容量。 */
    private static final int NARROW_BELOW = 65_535;

    private final DataSource dataSource;

    public ExtractionColumnTypeRepair(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    /** @return 本次改成 TEXT 的列（{@code 表.列}）；都已是 TEXT 时为空。 */
    public List<String> repair() {
        List<String> widened = new ArrayList<>();
        try (Connection c = dataSource.getConnection()) {
            String product = c.getMetaData().getDatabaseProductName().toLowerCase(Locale.ROOT);
            for (String[] tc : COLUMNS) {
                if (!isVarchar(c, tc[0], tc[1])) continue;
                try {
                    widen(c, product, tc[0], tc[1]);
                    widened.add(tc[0] + "." + tc[1]);
                    log.info("dev-board#2908: widened {}.{} from varchar to text", tc[0], tc[1]);
                } catch (SQLException e) {
                    log.error("dev-board#2908: could not widen {}.{} to text; runs with long column lists will fail until it is ({})",
                            tc[0], tc[1], e.getMessage());
                }
            }
        } catch (SQLException e) {
            log.error("dev-board#2908: could not check the extraction column types ({})", e.getMessage());
        }
        return widened;
    }

    private static boolean isVarchar(Connection c, String table, String column) throws SQLException {
        DatabaseMetaData md = c.getMetaData();
        String t = md.storesUpperCaseIdentifiers() ? table.toUpperCase(Locale.ROOT) : table;
        String col = md.storesUpperCaseIdentifiers() ? column.toUpperCase(Locale.ROOT) : column;
        try (ResultSet r = md.getColumns(c.getCatalog(), c.getSchema(), t, col)) {
            while (r.next()) {
                // 模式里的 _ 是通配符，只认名字完全相同的那一行
                if (!table.equalsIgnoreCase(r.getString("TABLE_NAME")) || !column.equalsIgnoreCase(r.getString("COLUMN_NAME"))) continue;
                String type = r.getString("TYPE_NAME");
                if (type == null) return false;
                type = type.toLowerCase(Locale.ROOT);
                if (!type.equals("varchar") && !type.equals("character varying")) return false;
                // H2 的 PostgreSQL 模式把 TEXT 建成不限长的 CHARACTER VARYING（上限 10 亿字），PostgreSQL 不写长度的
                // varchar 报 2147483647：这些都不用改，只改写了较短长度的那种
                int size = r.getInt("COLUMN_SIZE");
                return size > 0 && size < NARROW_BELOW;
            }
        }
        return false;
    }

    private static void widen(Connection c, String product, String table, String column) throws SQLException {
        boolean auto = c.getAutoCommit();
        try (Statement st = c.createStatement()) {
            if (product.contains("mysql") || product.contains("mariadb")) {
                // 两列都可空，MODIFY 保持可空
                st.execute("ALTER TABLE " + table + " MODIFY COLUMN " + column + " TEXT");
                return;
            }
            if (product.contains("postgresql")) {
                c.setAutoCommit(false);
                try {
                    st.execute("SET LOCAL lock_timeout = '10s'");
                    st.execute("ALTER TABLE " + table + " ALTER COLUMN " + column + " TYPE TEXT");
                    c.commit();
                } catch (SQLException e) {
                    c.rollback();
                    throw e;
                }
                return;
            }
            // H2（桌面库，MODE=PostgreSQL）：SET DATA TYPE 保留可空与默认值
            st.execute("ALTER TABLE " + table + " ALTER COLUMN " + column + " SET DATA TYPE TEXT");
        } finally {
            if (c.getAutoCommit() != auto) c.setAutoCommit(auto);
        }
    }
}
