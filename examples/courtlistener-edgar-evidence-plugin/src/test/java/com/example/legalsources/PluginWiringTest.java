// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.example.legalsources;

import com.checkba.plugin.api.Settings;
import com.checkba.plugin.api.PluginHost;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PluginWiringTest {

    /** The host refuses to register a provider whose sourceId is not declared in the manifest. */
    @Test
    void manifestDeclaresEverySourceIdAndSetting() throws Exception {
        JsonNode m = new ObjectMapper().readTree(Files.readString(Path.of("manifest.json")));
        List<String> declared = new ArrayList<>();
        m.path("contributes").path("evidenceSources").forEach(s -> {
            assertEquals("spi", s.path("transport").asText());
            declared.add(s.path("sourceId").asText());
        });
        assertEquals(List.of(new CourtListenerProvider().sourceId(), new EdgarFilingsProvider().sourceId()), declared);
        for (String id : declared) {
            assertTrue(id.startsWith(m.path("id").asText() + "."), id);
        }
        List<String> keys = new ArrayList<>();
        m.path("settings").forEach(s -> keys.add(s.path("key").asText()));
        assertEquals(List.of(CourtListenerProvider.TOKEN_SETTING, EdgarFilingsProvider.UA_SETTING), keys);
        assertTrue(m.path("settings").get(0).path("secret").asBoolean(), "the token must be a secret setting");
        assertTrue(m.path("permissions").toString().contains("network"));
    }

    @Test
    void pluginSettingWinsOverEnvironment() {
        Settings settings = (Settings) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{Settings.class},
                (p, method, args) -> "get".equals(method.getName())
                        ? Map.of(EdgarFilingsProvider.UA_SETTING, "Setting Org ops@example.net").get(args[0]) : null);
        PluginHost host = (PluginHost) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{PluginHost.class},
                (p, method, args) -> "settings".equals(method.getName()) ? settings : null);

        var t = FixtureTransport.of("edgar-submissions.json");
        var provider = new EdgarFilingsProvider(t, name -> "Env Org env@example.org", FixtureTransport.CLOCK);
        provider.retrieve(new com.checkba.plugin.api.evidence.EvidenceQuery("1", "CIK 999999", null, null, null, 1));
        assertEquals("Env Org env@example.org", t.header("User-Agent"));

        provider.setHost(host);
        provider.retrieve(new com.checkba.plugin.api.evidence.EvidenceQuery("1", "CIK 999999", null, null, null, 1));
        assertEquals("Setting Org ops@example.net", t.header("User-Agent"));
    }
}
