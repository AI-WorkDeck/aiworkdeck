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

/**
 * 测试类跑完后，放掉它自己建的 mock。
 *
 * Mockito inline 模式把每个 mock 登记在 JVM 级的表里；桩或调用记录只要又指回这个 mock，它就再也回收不了。
 * 每个方法都新建一批 mock 的测试类，会把这些 mock 连同它们抓着的对象一直留到整套测试结束。
 * Spring 测试类只算测试方法开始以后建的：之前建的可能是缓存上下文里的 bean，后面的类还要用，
 * 由 {@link ClosedContextReleaseListener} 在上下文关闭后放。
 *
 * 非 Spring 测试类常把装着 mock 的服务注册进 {@link AuthController} 的静态指针。mock 放掉以后再碰它会报错，
 * 所以这类测试跑完，把指针放回它开始前的值；Spring 测试由 {@link StaticAuthPointerResetListener} 管。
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

    /** 当前非 Spring 测试类开始前的 AuthController 静态指针；顺序同 {@link StaticAuthPointerResetListener#POINTERS}。 */
    private static Object[] pointersBefore;

    @Override
    public void beforeAll(ExtensionContext context) {
        if (!isOuter(context) || usesSpring(outer(context))) return;
        pointersBefore = Arrays.stream(StaticAuthPointerResetListener.POINTERS)
                .map(pointer -> ReflectionTestUtils.getField(AuthController.class, pointer)).toArray();
        Mockito.framework().addListener(LISTENER);
    }

    @Override
    public void beforeEach(ExtensionContext context) {
        if (usesSpring(outer(context))) Mockito.framework().addListener(LISTENER);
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
