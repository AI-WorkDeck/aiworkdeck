// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.testsupport;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import java.util.HashMap;
import java.util.Map;

/**
 * pom.xml starts every test JVM with awd.test.local-only, which refuses a backend that could reach a server outside this
 * computer. Here every such address gets a value on this computer where nothing listens. A test that needs an address sets
 * it as usual (test properties win); a test about the official addresses themselves, which starts no backend, sets
 * {@code awd.test.local-only=false}.
 */
public class LocalAddressesEnvironmentPostProcessor implements EnvironmentPostProcessor, Ordered {

    public static final String SWITCH = "awd.test.local-only";
    /** Off only in the tests of the check itself, which leave an address out on purpose. */
    public static final String DEFAULTS = "awd.test.local-addresses";

    private static final String NOWHERE = "http://127.0.0.1:9";

    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE - 10; // before the site of the user is worked out
    }

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        if (!environment.getProperty(SWITCH, Boolean.class, false) || !environment.getProperty(DEFAULTS, Boolean.class, true)) return;
        Map<String, Object> values = new HashMap<>();
        for (String key : new String[]{"ai.account.base-url", "mobile.relay.base-url", "cloud.collab.base-url", "feedback.upload.url",
                "telemetry.ingest-url", "ai.plugins.registry-url", "ai.skills.registry-url", "ai.packs.base-urls", "ai.packs.revoked-url"}) {
            values.put(key, NOWHERE);
        }
        environment.getPropertySources().addBefore(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                new MapPropertySource("testLocalAddresses", values));
    }
}
