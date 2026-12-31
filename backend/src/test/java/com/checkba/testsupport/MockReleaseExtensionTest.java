// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.testsupport;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;

import java.lang.ref.WeakReference;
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
