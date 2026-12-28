// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.account;

import com.checkba.model.entity.AccountBinding;
import com.checkba.repository.AccountBindingRepository;
import com.checkba.service.mobile.MobileBillingClient;
import com.checkba.service.mobile.MobileBillingClient.MobileBillingException;
import com.checkba.service.mobile.MobileBillingKind;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 列出「官网已注销、本机还留着」的账号及各表行数，供人工核对。<b>只读，没有删除能力。</b>
 *
 * <p>依据：逐条账户关联拿官网账户 id 问官网有没有这个账户，只认官网明确回答的「查无此账户」；
 * 官网连不上或答不清时整份报告作废，不把「问不到」当成「已注销」。
 * 关联行已不在的账号无从对照，不会出现在报告里。
 */
@Service
@ConditionalOnProperty(name = "security.awdk-login-enabled", havingValue = "true")
public class ClosedAccountReport {

    /**
     * rows 只含有行的表；只有编号与行数，不带任何内容。
     * lastActiveAt = 最近一次登录、使用或活动记录的时间（服务器时间），没有就是 null：官网那边注销后，
     * 本机账号可能仍在用手机验证码登录，近期还有活动的先别清。
     */
    public record Entry(Long userId, String lastActiveAt, Map<String, Long> rows) {}

    /** checked = 核对过的账户关联数。 */
    public record Report(int checked, List<Entry> accounts) {}

    private final AccountBindingRepository bindings;
    private final MobileBillingClient website;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate readOnly;

    public ClosedAccountReport(AccountBindingRepository bindings, MobileBillingClient website, JdbcTemplate jdbc,
                               PlatformTransactionManager transactions) {
        this.bindings = bindings;
        this.website = website;
        this.jdbc = jdbc;
        this.readOnly = new TransactionTemplate(transactions);
        this.readOnly.setReadOnly(true); // PostgreSQL 会拒绝这个事务里的任何写入
    }

    /** @throws MobileBillingException 官网没有明确回答 */
    public Report build() {
        List<AccountBinding> all = bindings.findAll();
        List<Long> closed = all.stream().filter(b -> closedOnWebsite(b.getExternalAccountId()))
                .map(AccountBinding::getUserId).distinct().sorted().toList();
        return readOnly.execute(status -> {
            List<String> tables = jdbc.queryForList("select table_name from information_schema.columns"
                    + " where lower(table_schema) = 'public' and lower(column_name) = 'user_id' order by table_name", String.class);
            List<Entry> accounts = new ArrayList<>();
            for (Long userId : closed) {
                Map<String, Long> rows = new LinkedHashMap<>();
                put(rows, "app_users", "id", userId);
                for (String table : tables) put(rows, table, "user_id", userId);
                accounts.add(new Entry(userId, lastActiveAt(userId), rows));
            }
            return new Report(all.size(), accounts);
        });
    }

    private String lastActiveAt(Long userId) {
        java.sql.Timestamp latest = null;
        for (String source : List.of("timestamp) from user_activity_log", "last_used_at) from user_session",
                "last_used_at) from device_token", "last_login_at) from account_binding", "last_seen_at) from mobile_device_state")) {
            java.sql.Timestamp at = jdbc.queryForObject("select max(" + source + " where user_id = ?", java.sql.Timestamp.class, userId);
            if (at != null && (latest == null || at.after(latest))) latest = at;
        }
        return latest == null ? null : latest.toLocalDateTime().truncatedTo(java.time.temporal.ChronoUnit.SECONDS).toString();
    }

    /** 表名来自本库的 information_schema，不是外部输入。 */
    private void put(Map<String, Long> rows, String table, String column, Long userId) {
        Long count = jdbc.queryForObject("select count(*) from " + table + " where " + column + " = ?", Long.class, userId);
        if (count != null && count > 0) rows.put(table, count);
    }

    private boolean closedOnWebsite(String accountId) {
        try {
            website.balance(accountId);
            return false;
        } catch (MobileBillingException e) {
            if (e.getKind() == MobileBillingKind.NOT_FOUND) return true;
            throw e;
        }
    }
}
