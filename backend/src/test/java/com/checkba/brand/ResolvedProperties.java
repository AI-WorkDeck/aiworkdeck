// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.brand;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.env.PropertySource;

import java.util.Map;
import java.util.TreeMap;

/** Every property of application*.yml as the running program sees it, without starting the application. */
final class ResolvedProperties {

    @Configuration
    static class Nothing { }

    private ResolvedProperties() { }

    /**
     * List items ("a[0]", "a[1]") are joined with commas under "a", the other way to write the same list. When both are
     * there, the items win: they come from the chosen site, which overrides application.yml.
     */
    static Map<String, String> of(String... profiles) {
        SpringApplication app = new SpringApplication(Nothing.class);
        app.setWebApplicationType(WebApplicationType.NONE);
        app.setLogStartupInfo(false);
        app.setBannerMode(org.springframework.boot.Banner.Mode.OFF);
        app.setRegisterShutdownHook(false);
        app.setAdditionalProfiles(profiles);
        try (var context = app.run("--awd.test.local-only=false")) { // the addresses of an installed app
            var env = context.getEnvironment();
            Map<String, String> flat = new TreeMap<>();
            for (PropertySource<?> source : env.getPropertySources()) {
                if (!source.getName().contains("application") && !source.getName().equals("awdSiteProfile")) continue;
                for (String key : ((EnumerablePropertySource<?>) source).getPropertyNames()) {
                    String value;
                    try { value = env.getProperty(key); } catch (IllegalArgumentException e) { value = "<unresolved>"; }
                    flat.put(key, value == null ? "" : value.replace(System.getProperty("user.home"), "~").strip());
                }
            }
            Map<String, String> out = new TreeMap<>();
            Map<String, String> items = new TreeMap<>();
            flat.forEach((key, value) -> {
                if (key.endsWith("]")) items.merge(key.replaceFirst("\\[\\d+]$", ""), value, (a, b) -> a + "," + b);
                else out.put(key, value);
            });
            out.putAll(items);
            return out;
        }
    }
}
