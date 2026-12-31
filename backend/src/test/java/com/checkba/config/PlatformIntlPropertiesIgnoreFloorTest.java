// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySource;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.core.io.ClassPathResource;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The shipped excluded-provider list is a floor: outside config can add names, never drop one. */
class PlatformIntlPropertiesIgnoreFloorTest {

    private static final List<String> OLD_SIX =
            List.of("DeepSeek", "Moonshot AI", "Alibaba", "Baidu", "SiliconFlow", "StreamLake");

    /** The list shipped in application.yml (read alone: other keys in the block use ${...} placeholders). */
    private static List<String> shipped() throws Exception {
        var yml = new YamlPropertySourceLoader().load("application", new ClassPathResource("application.yml")).get(0);
        return new Binder(ConfigurationPropertySources.from(yml))
                .bind("platform.intl.ignore-providers", Bindable.listOf(String.class)).get();
    }

    /** Binds platform.intl the way Spring does, from one outside source only. */
    private static PlatformIntlProperties bind(ConfigurationPropertySource source) {
        return new Binder(source).bindOrCreate("platform.intl", PlatformIntlProperties.class);
    }

    private static PlatformIntlProperties bindEnv(String value) {
        var env = new SystemEnvironmentPropertySource("env", Map.of("PLATFORM_INTL_IGNORE_PROVIDERS", value));
        return bind(ConfigurationPropertySources.from(env).iterator().next());
    }

    @Test
    @DisplayName("code default = shipped yml list, and the shipped list has the excluded provider")
    void codeDefaultMatchesShippedYml() throws Exception {
        assertEquals(shipped(), PlatformIntlProperties.defaults().ignore());
        assertEquals(shipped(), new PlatformIntlProperties().ignore());
        assertEquals(7, shipped().size());
        assertEquals("GMICloud", shipped().get(6));
    }

    @Test
    @DisplayName("env var set to the old six names: the excluded provider is still ignored")
    void envWithOldSixKeepsTheExcludedProvider() throws Exception {
        assertEquals(shipped(), bindEnv(String.join(",", OLD_SIX)).ignore());
    }

    @Test
    @DisplayName("-D / outside yml with the old six names (indexed): the excluded provider is still ignored")
    void indexedOverrideWithOldSixKeepsTheExcludedProvider() throws Exception {
        var map = new MapConfigurationPropertySource();
        for (int i = 0; i < OLD_SIX.size(); i++) map.put("platform.intl.ignore-providers[" + i + "]", OLD_SIX.get(i));
        assertEquals(shipped(), bind(map).ignore());
    }

    @Test
    @DisplayName("env var set empty: all shipped names stay")
    void emptyOverrideKeepsAllShippedNames() throws Exception {
        assertEquals(shipped(), bindEnv("").ignore());
        var p = new PlatformIntlProperties();
        p.setIgnoreProviders(List.of());
        assertEquals(shipped(), p.ignore());
        p.setIgnoreProviders(null);
        assertEquals(shipped(), p.ignore());
    }

    @Test
    @DisplayName("an extra name is added after the shipped ones, without duplicates")
    void extraNameIsAdded() throws Exception {
        List<String> expected = new ArrayList<>(shipped());
        expected.add("ExtraHost");
        assertEquals(expected, bindEnv("DeepSeek,ExtraHost,GMICloud").ignore());
        var map = new MapConfigurationPropertySource(Map.of("platform.intl.ignore-providers", "ExtraHost"));
        assertEquals(expected, bind(map).ignore());
        assertEquals(8, bind(map).ignore().size());
    }

    @Test
    @DisplayName("not set at all: same as the shipped list")
    void notSetIsTheShippedList() throws Exception {
        assertEquals(shipped(), bind(new MapConfigurationPropertySource()).ignore());
    }
}
