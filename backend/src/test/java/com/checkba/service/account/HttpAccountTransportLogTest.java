// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.account;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 带换行的 Key 放不进请求头，JDK 的异常文字里带着整个值：日志只写异常类名。 */
class HttpAccountTransportLogTest {

    @Test
    void aKeyThatCannotBeSentIsNotWrittenToTheLog() {
        Logger logger = (Logger) LoggerFactory.getLogger(HttpAccountTransport.class);
        Level before = logger.getLevel();
        ListAppender<ILoggingEvent> logged = new ListAppender<>();
        logged.start();
        logger.setLevel(Level.DEBUG);
        logger.addAppender(logged);
        try {
            HttpAccountTransport transport = new HttpAccountTransport();
            transport.send("GET", "http://127.0.0.1:1/api/account/me", "awdk_secret\nvalue", null);
            transport.sendMultipart("POST", "http://127.0.0.1:1/api/account/avatar", "awdk_secret\nvalue",
                    new AccountTransport.Multipart("file", "a.png", "image/png", new byte[0]));
        } finally {
            logger.detachAppender(logged);
            logger.setLevel(before);
        }
        assertEquals(2, logged.list.size());
        for (ILoggingEvent line : logged.list) {
            assertTrue(line.getFormattedMessage().endsWith("IllegalArgumentException"), line.getFormattedMessage());
            assertFalse(line.getFormattedMessage().contains("awdk_secret"));
        }
    }
}
