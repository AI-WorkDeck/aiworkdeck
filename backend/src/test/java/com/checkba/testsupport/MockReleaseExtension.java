// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.testsupport;

import com.checkba.controller.AuthController;
import org.junit.jupiter.api.extension.AfterAllCallback;
import org.junit.jupiter.api.extension.AfterEachCallback;
import org.junit.jupiter.api.extension.BeforeAllCallback;
import org.junit.jupiter.api.extension.BeforeEachCallback;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.platform.commons.support.AnnotationSupport;
import org.mockito.Mockito;
import org.mockito.listeners.MockCreationListener;
import org.springframework.test.context.junit.jupiter.SpringExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Predicate;

/**
 * 测试类跑完后，放掉它自己建的 mock。
 *
 * Mockito inline 模式把每个 mock 登记在 JVM 级的表里；桩或调用记录只要又指回这个 mock，它就再也回收不了。
 * 每个方法都新建一批 mock 的测试类，会把这些 mock 连同它们抓着的对象一直留到整套测试结束。
 * Spring 测试类只算测试方法开始以后建的：之前建的可能是缓存上下文里的 bean，后面的类还要用，
 * 由 {@link ClosedContextReleaseListener} 在上下文关闭后放。
 *
 * 测试类常把 mock 或装着 mock 的服务留在 {@link AuthController} 的静态指针里（包括在测试方法里 new AuthController 的
 * Spring 测试类）。mock 放掉以后再碰它会报错，所以每个类跑完，都把指针放回它开始前的值。这期间上下文已经关闭的不放回，见
 * {@link #forget}；Spring 测试方法开始前由 {@link StaticAuthPointerResetListener} 另外钉到当前上下文。
 *
 * 由 junit-platform.properties 和 META-INF/services 自动挂到所有测试类。
 */
public class MockReleaseExtension implements BeforeAllCallback, BeforeEachCallback, AfterEachCallback, AfterAllCallback {

    private static final List<WeakReference<Object>> CREATED = new ArrayList<>();
    private static final MockCreationListener LISTENER = (mock, settings) -> {
        synchronized (CREATED) {
            CREATED.add(new WeakReference<>(mock));
        }
    };

    /** 当前测试类开始前的 AuthController 静态指针；顺序同 {@link StaticAuthPointerResetListener#POINTERS}。 */
    private static Object[] pointersBefore;

    @Override
    public void beforeAll(ExtensionContext context) {
        if (!isOuter(context)) return;
        pointersBefore = Arrays.stream(StaticAuthPointerResetListener.POINTERS)
                .map(pointer -> ReflectionTestUtils.getField(AuthController.class, pointer)).toArray();
        if (!usesSpring(outer(context))) listen();
    }

    @Override
    public void beforeEach(ExtensionContext context) {
        if (usesSpring(outer(context))) listen();
    }

    @Override
    public void afterEach(ExtensionContext context) {
        if (usesSpring(outer(context))) Mockito.framework().removeListener(LISTENER);
    }

    @Override
    public void afterAll(ExtensionContext context) {
        if (!isOuter(context)) return;
        Mockito.framework().removeListener(LISTENER);
        if (pointersBefore != null) {
            for (int i = 0; i < pointersBefore.length; i++) {
                ReflectionTestUtils.setField(AuthController.class, StaticAuthPointerResetListener.POINTERS[i], pointersBefore[i]);
            }
            pointersBefore = null;
        }
        release();
    }

    /** 同一个监听登记两次 Mockito 会报 RedundantListenerException，所以先移掉。 */
    private static void listen() {
        Mockito.framework().removeListener(LISTENER);
        Mockito.framework().addListener(LISTENER);
    }

    /** 上下文关闭时调用：它的服务不再放回静态指针。 */
    static void forget(Predicate<Object> closed) {
        if (pointersBefore == null) return;
        for (int i = 0; i < pointersBefore.length; i++) {
            if (pointersBefore[i] != null && closed.test(pointersBefore[i])) pointersBefore[i] = null;
        }
    }

    private static boolean isOuter(ExtensionContext context) {
        return context.getRequiredTestClass().getEnclosingClass() == null;
    }

    private static Class<?> outer(ExtensionContext context) {
        Class<?> test = context.getRequiredTestClass();
        while (test.getEnclosingClass() != null) test = test.getEnclosingClass();
        return test;
    }

    static void release() {
        synchronized (CREATED) {
            for (WeakReference<Object> created : CREATED) {
                Object mock = created.get();
                if (mock != null) Mockito.framework().clearInlineMock(mock);
            }
            CREATED.clear();
        }
    }

    /** 外层类或它的任一内部类用了 Spring，就整类按 Spring 测试算。 */
    static boolean usesSpring(Class<?> test) {
        return AnnotationSupport.findRepeatableAnnotations(test, ExtendWith.class).stream()
                .flatMap(extend -> Arrays.stream(extend.value())).anyMatch(SpringExtension.class::isAssignableFrom)
                || Arrays.stream(test.getDeclaredClasses()).anyMatch(MockReleaseExtension::usesSpring);
    }
}
