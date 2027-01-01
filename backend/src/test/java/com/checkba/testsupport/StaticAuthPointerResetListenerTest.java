// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.testsupport;

import com.checkba.controller.AuthController;
import com.checkba.repository.UserSessionRepository;
import com.checkba.service.ProjectFileAccessService;
import com.checkba.service.SystemSettingService;
import com.checkba.service.UserService;
import com.checkba.service.UserSessionService;
import com.checkba.service.vault.VaultLocalAiFolders;
import com.checkba.service.vault.VaultService;
import com.checkba.storage.ProjectStorageResolver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.test.context.TestContext;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** A closed test context must not stay behind in the static fields of AuthController or ProjectFileAccessService; a living one stays. */
class StaticAuthPointerResetListenerTest {

    private Object before;
    private ProjectFileAccessService.LocalAiPlaces beforeLocalAiPlaces;

    @BeforeEach
    void remember() {
        before = pointer();
        beforeLocalAiPlaces = localAiPlaces();
    }

    @AfterEach
    void restore() {
        AuthController.registerUserSessionService((UserSessionService) before);
        ProjectFileAccessService.setLocalAiPlaces(beforeLocalAiPlaces);
    }

    private static Object pointer() {
        return ReflectionTestUtils.getField(AuthController.class, "staticUserSessionService");
    }

    private static ProjectFileAccessService.LocalAiPlaces localAiPlaces() {
        return (ProjectFileAccessService.LocalAiPlaces)
                ReflectionTestUtils.getField(ProjectFileAccessService.class, "localAiPlaces");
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

    private static AnnotationConfigApplicationContext localAiContext(boolean localMode) {
        var context = new AnnotationConfigApplicationContext();
        context.registerBean(VaultLocalAiFolders.class, () -> new VaultLocalAiFolders(
                mock(VaultService.class), mock(SystemSettingService.class), mock(ProjectStorageResolver.class), localMode));
        context.refresh();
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

    /** A cached context does not build its AuthController again, so nothing else would bring its UserService back. */
    @Test
    void userServiceIsPinnedToTheCurrentContext() {
        Object userServiceBefore = ReflectionTestUtils.getField(AuthController.class, "staticUserService");
        try (var context = new AnnotationConfigApplicationContext()) {
            context.registerBean(UserService.class, () -> mock(UserService.class));
            context.refresh();
            TestContext test = mock(TestContext.class);
            when(test.getApplicationContext()).thenReturn(context);

            new StaticAuthPointerResetListener().beforeTestMethod(test);

            assertSame(context.getBean(UserService.class), ReflectionTestUtils.getField(AuthController.class, "staticUserService"));
        } finally {
            ReflectionTestUtils.setField(AuthController.class, "staticUserService", userServiceBefore);
        }
    }

    /** The cache may evict the older context while a later test class runs; its service must not come back when that class ends. */
    @Test
    void aServiceWhoseContextClosedDuringTheClassIsNotPutBack() {
        var older = contextAfterATestMethod();
        MockReleaseExtension extension = new MockReleaseExtension();

        extension.beforeAll(MockReleaseExtensionTest.contextOf(Outer.class));
        older.close();
        extension.afterAll(MockReleaseExtensionTest.contextOf(Outer.class));
        Object after = pointer();
        restore();
        extension.beforeAll(MockReleaseExtensionTest.contextOf(StaticAuthPointerResetListenerTest.class)); // keep tracking this class's mocks

        assertTrue(after == null);
    }

    @Test
    void localAiPlacesPinnedForDesktopContextAndClearedAfterClass() {
        var listener = new StaticAuthPointerResetListener();
        try (var desktop = localAiContext(true)) {
            TestContext test = mock(TestContext.class);
            when(test.hasApplicationContext()).thenReturn(true);
            when(test.getApplicationContext()).thenReturn(desktop);

            listener.beforeTestMethod(test);
            assertSame(desktop.getBean(VaultLocalAiFolders.class), localAiPlaces());

            listener.afterTestClass(test);
            assertNull(localAiPlaces());
        }
    }

    @Test
    void closingContextClearsOwnLocalAiPlacesButLeavesNewerContextAlone() {
        var listener = new StaticAuthPointerResetListener();
        var older = localAiContext(true);
        TestContext olderTest = mock(TestContext.class);
        when(olderTest.getApplicationContext()).thenReturn(older);
        listener.beforeTestMethod(olderTest);
        assertSame(older.getBean(VaultLocalAiFolders.class), localAiPlaces());

        try (var newer = localAiContext(true)) {
            TestContext newerTest = mock(TestContext.class);
            when(newerTest.getApplicationContext()).thenReturn(newer);
            listener.beforeTestMethod(newerTest);
            assertSame(newer.getBean(VaultLocalAiFolders.class), localAiPlaces());

            older.close();
            assertSame(newer.getBean(VaultLocalAiFolders.class), localAiPlaces());
        }
        assertNull(localAiPlaces());
    }

    @Test
    void serverContextClearsLeftoverLocalAiPlaces() {
        var listener = new StaticAuthPointerResetListener();
        try (var desktop = localAiContext(true); var server = localAiContext(false)) {
            TestContext desktopTest = mock(TestContext.class);
            when(desktopTest.getApplicationContext()).thenReturn(desktop);
            listener.beforeTestMethod(desktopTest);
            assertSame(desktop.getBean(VaultLocalAiFolders.class), localAiPlaces());

            TestContext serverTest = mock(TestContext.class);
            when(serverTest.getApplicationContext()).thenReturn(server);
            listener.beforeTestMethod(serverTest);
            assertNull(localAiPlaces());
        }
    }
}
