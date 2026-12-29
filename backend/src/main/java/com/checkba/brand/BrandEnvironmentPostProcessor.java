// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.brand;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.config.ConfigDataEnvironmentPostProcessor;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

/**
 * Publishes the brand as {@code brand.*} properties, which application*.yml uses as defaults
 * ({@code ${SMS_SIGN_NAME:${brand.messaging.sms.signName:}}}). Environment variables override those as before.
 * Runs before the yml files are read, because they may be resolved while they are loaded.
 */
public class BrandEnvironmentPostProcessor implements EnvironmentPostProcessor, Ordered {

    @Override
    public int getOrder() {
        return ConfigDataEnvironmentPostProcessor.ORDER - 1;
    }

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        // For plugin jars, which run in this process and know no brand
        System.setProperty("awd.host.name", BrandConfig.get().name());
        System.setProperty("awd.host.data-dir", BrandConfig.get().dataDir().toString());
        environment.getPropertySources().addLast(new MapPropertySource("awdBrand", BrandConfig.get().properties()));
    }
}
