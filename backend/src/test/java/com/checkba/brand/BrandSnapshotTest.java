// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.brand;

import com.checkba.util.ProductIdentity;
import com.checkba.version.OfficialCloudEndpoint;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * The default brand gives the backend the values it had when they were written in application*.yml. The golden file was
 * recorded from the code before the brand folder was read; it lists the properties that hold a brand value.
 * After a wanted change: mvn test -Dtest=BrandSnapshotTest -Dbrand.golden.write=true, and say why in the PR.
 */
class BrandSnapshotTest {

    private static final Path GOLDEN = Path.of("../brand/fixtures/golden/backend/properties.json");
    private static final Pattern BRAND_VALUE =
            Pattern.compile("aiworkdeck|workdeck\\.ai|AI ?WorkDeck|公富|京微|SMS_\\d|PUBLIC KEY", Pattern.CASE_INSENSITIVE);
    private static final ObjectMapper JSON = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

    @Test
    void propertiesOfTheDefaultBrandAreUnchanged() throws Exception {
        Map<String, Map<String, String>> now = new TreeMap<>();
        for (String profile : new String[]{"default", "desktop", "cloud", "case"}) {
            now.put(profile, profile.equals("default") ? ResolvedProperties.of() : ResolvedProperties.of(profile));
        }
        // -Dbrand.dump=<file>: every property, to compare two commits by hand
        String dump = System.getProperty("brand.dump");
        if (dump != null) JSON.writeValue(Path.of(dump).toFile(), now);
        if (Boolean.getBoolean("brand.golden.write")) {
            now.values().forEach(m -> m.values().removeIf(v -> !BRAND_VALUE.matcher(v).find()));
            Files.writeString(GOLDEN, JSON.writeValueAsString(now) + "\n");
            return;
        }
        Map<?, ?> golden = JSON.readValue(GOLDEN.toFile(), Map.class);
        golden.forEach((profile, expected) -> ((Map<?, ?>) expected).forEach((key, value) ->
                assertEquals(value, now.get(profile).get(key), profile + ": " + key)));
    }

    /** Values that were constants in Java. */
    @Test
    void constantsOfTheDefaultBrandAreUnchanged() {
        assertEquals("AIWorkDeck/" + ProductIdentity.version() + " (x)", ProductIdentity.userAgent("x"));
        assertEquals("AI WorkDeck " + ProductIdentity.version(), ProductIdentity.applicationName());
        assertEquals("https://case.aiworkdeck.com", OfficialCloudEndpoint.resolve("", "https://www.aiworkdeck.com"));
        assertNull(OfficialCloudEndpoint.resolve("", "https://www.workdeck.ai"));
        assertEquals("[https://addin.aiworkdeck.com, https://addin.workdeck.ai]",
                BrandConfig.get().hosts("cloudBackend").toString());
        assertEquals("hi@aiworkdeck.com", BrandConfig.get().supportEmail());
        assertEquals("https://github.com/AI-WorkDeck/aiworkdeck", BrandConfig.get().sourceUrl());
    }
}
