// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.testsupport;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;

import java.lang.ref.WeakReference;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

/** Spring 测试类：上下文里的 mock 不动，测试方法里建的放掉。 */
@SpringJUnitConfig(MockReleaseExtensionSpringTest.Config.class)
class MockReleaseExtensionSpringTest {

    @Configuration
    static class Config {
        @Bean
        Supplier<Object> shared() {
            Supplier<Object> bean = MockReleaseExtensionTest.supplier();
            when(bean.get()).thenReturn("stubbed");
            return bean;
        }
    }

    @Autowired Supplier<Object> shared;

    @Test
    void onlyMocksMadeInATestMethodAreFreed() throws Exception {
        WeakReference<Object> mock = MockReleaseExtensionTest.selfReferencing();

        MockReleaseExtension.release();

        assertThat(MockReleaseExtensionTest.collected(mock)).isTrue();
        assertThat(shared.get()).isEqualTo("stubbed");
    }
}
