// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.config;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.turbo.TurboFilter;
import ch.qos.logback.core.spi.FilterReply;
import jakarta.annotation.PostConstruct;
import org.slf4j.LoggerFactory;
import org.slf4j.Marker;
import org.springframework.stereotype.Component;

/**
 * Hibernate 的 SqlExceptionHelper 每次出错写两行：WARN「SQL Error: 23505, SQLState: 23505」与 ERROR 数据库原话。
 * 原话带字段的值（PostgreSQL 的 Detail: Key (phone)=(…)），所以 application.yml 把它关了；这里只放行前一行，错误码仍查得到。
 */
@Component
public class SqlErrorCodeLogFilter extends TurboFilter {

    private static final String HELPER = "org.hibernate.engine.jdbc.spi.SqlExceptionHelper";

    @PostConstruct
    void install() {
        if (!(LoggerFactory.getILoggerFactory() instanceof LoggerContext context)
                || context.getTurboFilterList().stream().anyMatch(SqlErrorCodeLogFilter.class::isInstance)) return;
        setContext(context);
        start();
        context.addTurboFilter(this);
    }

    @Override
    public FilterReply decide(Marker marker, Logger logger, Level level, String format, Object[] params, Throwable t) {
        if (!HELPER.equals(logger.getName())) return FilterReply.NEUTRAL;
        // format 为 null 是「这个级别开着吗」的询问：Hibernate 先问 ERROR，关着就连错误码那行也不写
        boolean asking = format == null && (level == Level.WARN || level == Level.ERROR);
        boolean codes = level == Level.WARN && format != null && format.matches("SQL Error: -?\\d+, SQLState: \\w{1,5}");
        return asking || codes ? FilterReply.ACCEPT : FilterReply.NEUTRAL;
    }
}
