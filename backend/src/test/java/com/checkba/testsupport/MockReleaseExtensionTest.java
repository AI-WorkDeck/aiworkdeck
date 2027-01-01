// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.testsupport;

import com.checkba.controller.AuthController;
import com.checkba.service.UserService;
import com.checkba.service.UserSessionService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.util.ReflectionTestUtils;

import java.lang.ref.WeakReference;
import java.lang.reflect.Proxy;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 测试类自己建的 mock，类跑完后要能被回收；扩展没有自动挂上时这里也会失败。 */
class MockReleaseExtensionTest {

    @Test
    void aMockThatPointsBackToItselfIsFreedOnlyAfterRelease() throws Exception {
        WeakReference<Object> mock = selfReferencing();
        assertThat(collected(mock)).isFalse();

        MockReleaseExtension.release();

        assertThat(collected(mock)).isTrue();
    }

    @Test
    void springIsFoundOnTheClassItsParentsAndItsInnerClasses() {
        assertThat(MockReleaseExtension.usesSpring(MockReleaseExtensionTest.class)).isFalse();
        assertThat(MockReleaseExtension.usesSpring(InheritsSpring.Child.class)).isTrue();
        assertThat(MockReleaseExtension.usesSpring(Outer.class)).isTrue();
    }

    @Test
    void aSessionServiceLeftBehindByAPlainTestClassIsPutBack() {
        Object before = ReflectionTestUtils.getField(AuthController.class, "staticUserSessionService");
        MockReleaseExtension extension = new MockReleaseExtension();
        ExtensionContext plainClass = contextOf(MockReleaseExtensionTest.class);

        extension.beforeAll(plainClass);
        AuthController.registerUserSessionService(mock(UserSessionService.class));
        extension.afterAll(plainClass);
        Object after = ReflectionTestUtils.getField(AuthController.class, "staticUserSessionService");
        extension.beforeAll(plainClass); // 本类剩下的方法还要靠它登记 mock

        assertThat(after == before).isTrue(); // 不让断言去打印已经清掉的 mock
    }

    /** AuthControllerFailedLoginAuditTest、ClientAccessConcurrencyTest 就是这样：Spring 测试在方法里 new AuthController(mock)。 */
    @Test
    void aUserServiceLeftBehindByASpringTestClassIsPutBack() {
        Object before = ReflectionTestUtils.getField(AuthController.class, "staticUserService");
        // 和本类开始前的值不同；否则放回的是本类存下的那份，也会通过
        UserService current = mock(UserService.class);
        ReflectionTestUtils.setField(AuthController.class, "staticUserService", current);
        MockReleaseExtension extension = new MockReleaseExtension();

        extension.beforeAll(contextOf(Outer.class));
        ReflectionTestUtils.setField(AuthController.class, "staticUserService", mock(UserService.class));
        extension.afterAll(contextOf(Outer.class));
        Object after = ReflectionTestUtils.getField(AuthController.class, "staticUserService");
        ReflectionTestUtils.setField(AuthController.class, "staticUserService", before);
        extension.beforeAll(contextOf(MockReleaseExtensionTest.class)); // 本类剩下的方法还要靠它登记 mock

        assertThat(after == current).isTrue();
    }

    static ExtensionContext contextOf(Class<?> test) {
        return (ExtensionContext) Proxy.newProxyInstance(MockReleaseExtensionTest.class.getClassLoader(),
                new Class<?>[]{ExtensionContext.class}, (proxy, method, args) ->
                        method.getName().equals("getRequiredTestClass") ? test : null);
    }

    @SuppressWarnings("unchecked")
    static Supplier<Object> supplier() {
        return mock(Supplier.class);
    }

    static WeakReference<Object> selfReferencing() {
        Supplier<Object> mock = supplier();
        when(mock.get()).thenAnswer(call -> mock);
        return new WeakReference<>(mock);
    }

    static boolean collected(WeakReference<Object> ref) throws InterruptedException {
        for (int i = 0; i < 10 && ref.get() != null; i++) {
            System.gc();
            Thread.sleep(50);
        }
        return ref.get() == null;
    }
}

class InheritsSpring {
    @SpringBootTest
    abstract static class Base { }

    static class Child extends Base { }
}

class Outer {
    @SpringBootTest
    static class Inner { }
}
