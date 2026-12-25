// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.util;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import ch.qos.logback.core.read.ListAppender;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 收下某个 logger 名下写出的全部日志（含异常的说明与调用栈），级别默认放到最细；关闭时还原。 */
public final class CapturedLogs implements AutoCloseable {

    /** 埋进内容里的字串：一个中文、一个只有英文单词的。 */
    public static final String MARK = "独特字串QX7319";
    public static final String ENGLISH = "Zhangsan";

    private final Logger logger;
    private final Level previous;
    private final ListAppender<ILoggingEvent> events = new ListAppender<>();

    public CapturedLogs(String loggerName) {
        this(loggerName, Level.TRACE);
    }

    public CapturedLogs(String loggerName, Level level) {
        logger = (Logger) LoggerFactory.getLogger(loggerName);
        previous = logger.getLevel();
        logger.setLevel(level);
        events.start();
        logger.addAppender(events);
    }

    public String text() {
        return List.copyOf(events.list).stream().map(e -> e.getLevel() + " " + e.getLoggerName() + " " + e.getFormattedMessage()
                + (e.getThrowableProxy() == null ? "" : "\n" + ThrowableProxyUtil.asString(e.getThrowableProxy())))
                .collect(Collectors.joining("\n"));
    }

    /** 埋的字串一个都没有，要留的都在。 */
    public String assertClean(String... kept) {
        String out = text();
        assertFalse(out.contains(MARK) || out.contains(ENGLISH), out);
        for (String line : kept) assertTrue(out.contains(line), line + "\n" + out);
        return out;
    }

    @Override
    public void close() {
        logger.detachAppender(events);
        events.stop();
        logger.setLevel(previous);
    }
}
