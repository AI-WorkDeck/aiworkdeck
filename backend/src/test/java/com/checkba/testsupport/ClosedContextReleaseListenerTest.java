// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.testsupport;

import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.actuate.autoconfigure.endpoint.EndpointAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.health.HealthEndpointAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.Environment;
import org.springframework.test.context.TestContext;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 关掉的测试上下文，不能再被 Spring Boot 的端点条件缓存留在堆里。 */
class ClosedContextReleaseListenerTest {

    private static final String CONDITION =
            "org.springframework.boot.actuate.autoconfigure.endpoint.condition.OnAvailableEndpointCondition";

    private final ClosedContextReleaseListener listener = new ClosedContextReleaseListener();

    @Test
    void aClosedContextLeavesTheEndpointCachesAndAnOpenOneStays() throws Exception {
        try (ConfigurableApplicationContext open = start()) {
            ConfigurableApplicationContext closed = start();
            Environment gone = closed.getEnvironment();
            assertThat(cache("accessResolversCache")).containsKeys(gone, open.getEnvironment());
            assertThat(cache("exposureOutcomeContributorsCache")).containsKeys(gone, open.getEnvironment());

            before(closed);
            closed.close();
            before(open);

            assertThat(cache("accessResolversCache")).doesNotContainKey(gone).containsKey(open.getEnvironment());
            assertThat(cache("exposureOutcomeContributorsCache")).doesNotContainKey(gone).containsKey(open.getEnvironment());
        }
    }

    private void before(ConfigurableApplicationContext ctx) {
        TestContext test = mock(TestContext.class);
        when(test.getApplicationContext()).thenReturn(ctx);
        listener.beforeTestMethod(test);
    }

    private static ConfigurableApplicationContext start() {
        return new SpringApplicationBuilder(EndpointAutoConfiguration.class, HealthEndpointAutoConfiguration.class)
                .web(WebApplicationType.NONE)
                .properties("spring.config.location=optional:classpath:/none/", "management.endpoints.web.exposure.include=health")
                .run();
    }

    @SuppressWarnings("unchecked")
    private static Map<Environment, Object> cache(String field) throws ClassNotFoundException {
        return (Map<Environment, Object>) ReflectionTestUtils.getField(Class.forName(CONDITION), field);
    }
}
