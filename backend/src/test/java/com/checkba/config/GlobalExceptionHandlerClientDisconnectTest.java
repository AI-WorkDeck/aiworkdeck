// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.config;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;

import java.io.IOException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * dev-board#1898: a client that hangs up mid-response is not a server fault. The release gate
 * counts ERROR lines, and the Beijing cloud logged 28 of these in a week. Real failures, including
 * outbound "broken pipe" from our own HTTP or DB clients, must stay ERROR.
 */
class GlobalExceptionHandlerClientDisconnectTest {

    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();
    private final Logger logger = (Logger) LoggerFactory.getLogger(GlobalExceptionHandler.class);
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();
    private Level previousLevel;

    @BeforeEach
    void attach() {
        previousLevel = logger.getLevel();
        logger.setLevel(Level.DEBUG);
        appender.start();
        logger.addAppender(appender);
    }

    @AfterEach
    void detach() {
        logger.detachAppender(appender);
        logger.setLevel(previousLevel);
    }

    private long errors() {
        return appender.list.stream().filter(e -> e.getLevel() == Level.ERROR).count();
    }

    @Test
    void clientDisconnectsAreNotLoggedAsErrorAndWriteNoBody() {
        Exception[] disconnects = {
                new AsyncRequestNotUsableException("Response not usable after response errors."),
                new AsyncRequestNotUsableException("ServletOutputStream failed to flush: java.io.IOException: Broken pipe",
                        new IOException("Broken pipe")),
                new IOException("Connection reset by peer"),
                new RuntimeException(new IOException("Broken pipe")),
        };
        for (Exception e : disconnects) {
            assertNull(handler.handleException(e), "no body can be written to a gone client: " + e);
        }
        assertEquals(0, errors(), () -> appender.list.toString());
        assertTrue(appender.list.stream().allMatch(e -> e.getLevel() == Level.DEBUG), () -> appender.list.toString());
    }

    @Test
    void realFailuresAndOutboundBrokenPipesStayErrors() {
        assertEquals(1, handler.handleException(new IllegalStateException("synthetic failure")).getBody().get("code"));
        assertEquals(1, handler.handleException(new org.springframework.web.client.ResourceAccessException(
                "I/O error on POST", new IOException("Broken pipe"))).getBody().get("code"));
        assertEquals(1, handler.handleException(new org.springframework.dao.DataAccessResourceFailureException(
                "db", new IOException("Connection reset by peer"))).getBody().get("code"));
        assertEquals(3, errors(), () -> appender.list.toString());
    }
}
