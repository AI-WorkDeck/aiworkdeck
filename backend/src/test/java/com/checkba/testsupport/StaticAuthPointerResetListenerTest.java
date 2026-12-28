// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.testsupport;

import com.checkba.controller.AuthController;
import com.checkba.repository.UserSessionRepository;
import com.checkba.service.UserSessionService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.test.context.TestContext;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** A closed test context must not stay behind in the static fields of AuthController; a living one stays. */
class StaticAuthPointerResetListenerTest {

    private Object before;

    @BeforeEach
    void remember() {
        before = pointer();
    }

    @AfterEach
    void restore() {
        AuthController.registerUserSessionService((UserSessionService) before);
    }

    private static Object pointer() {
        return ReflectionTestUtils.getField(AuthController.class, "staticUserSessionService");
    }

    private static AnnotationConfigApplicationContext contextAfterATestMethod() {
        var context = new AnnotationConfigApplicationContext();
        context.registerBean(UserSessionService.class, () -> new UserSessionService(mock(UserSessionRepository.class), 1));
        context.refresh();
        TestContext test = mock(TestContext.class);
        when(test.getApplicationContext()).thenReturn(context);
        new StaticAuthPointerResetListener().beforeTestMethod(test);
        assertSame(context.getBean(UserSessionService.class), pointer());
        return context;
    }

    @Test
    void closingTheContextClearsItsOwnServices() {
        contextAfterATestMethod().close();
        assertNull(pointer());
    }

    @Test
    void closingAnotherContextLeavesTheLivingServiceAlone() {
        var older = contextAfterATestMethod();
        try (var newer = contextAfterATestMethod()) {
            older.close();
            assertSame(newer.getBean(UserSessionService.class), pointer());
        }
    }
}
