// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.config;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** 手机接口的失败只记类名（dev-board#2588）：怎么部署、路径怎么写都一样。其他接口多记路径模板与位置，原话同样不写。 */
class GlobalExceptionHandlerPhoneLogTest {

    private static final String SECRET = "底价是三百万";

    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();
    private final Logger logger = (Logger) LoggerFactory.getLogger(GlobalExceptionHandler.class);
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();

    @BeforeEach
    void attach() {
        appender.start();
        logger.addAppender(appender);
    }

    @AfterEach
    void detach() {
        logger.detachAppender(appender);
        RequestContextHolder.resetRequestAttributes();
    }

    /** 这个请求失败两次（业务拒绝、兜底）之后，日志里有几行按手机接口记。原话哪一行都没有。 */
    private long phoneLines(String contextPath, String uri) {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", uri);
        request.setContextPath(contextPath);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        appender.list.clear();
        handler.handleIllegalArgumentException(new IllegalArgumentException(SECRET));
        handler.handleException(new IllegalStateException(SECRET));
        assertEquals(2, appender.list.size());
        assertEquals(0, appender.list.stream().filter(e -> e.getFormattedMessage().contains(SECRET)
                || e.getThrowableProxy() != null && String.valueOf(e.getThrowableProxy().getMessage()).contains(SECRET)).count());
        return appender.list.stream().filter(e -> e.getFormattedMessage().startsWith("Phone request")).count();
    }

    @Test
    void aPhoneRequestIsRecognisedUnderAContextPathAndHoweverItIsEncoded() {
        assertEquals(2, phoneLines("", "/api/mobile/assistants/1/chat"));
        assertEquals(2, phoneLines("/awd", "/awd/api/mobile/assistants/1/chat"));
        assertEquals(2, phoneLines("", "/api/%6dobile/assistants/1/chat"));
        assertEquals(0, phoneLines("", "/api/projects/1"));
        assertEquals(0, phoneLines("/awd", "/awd/api/projects/1"));
        assertEquals(0, phoneLines("", "/other/api/mobile/x"));
    }
}
