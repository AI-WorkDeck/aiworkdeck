// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.io.ClassPathResource;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The intl AI PPT image model is one line of config; the daily zero-retention check watches the same model. */
class IntlPptImageModelConfigTest {

    /** The shipped yml value (read directly: other keys in the block use ${...} placeholders a bare binder cannot resolve). */
    private static String shippedModel() throws Exception {
        var sources = new YamlPropertySourceLoader().load("application", new ClassPathResource("application.yml"));
        Object v = sources.get(0).getProperty("platform.intl.ppt-image-model");
        return v == null ? null : v.toString();
    }

    @Test
    void shippedDefaultIsAnOpenModelWithAZeroRetentionEndpoint() throws Exception {
        String model = shippedModel();
        assertEquals("microsoft/mai-image-2.7-flash", model);
        assertEquals(model, PlatformIntlProperties.defaults().getPptImageModel(), "code default = yml default");
        assertTrue(!model.startsWith("google/") && !model.startsWith("openai/") && !model.startsWith("anthropic/"),
                "the intl workspace refuses closed-weight models");
    }

    @Test
    void dailyZeroRetentionCheckWatchesTheSameModel() throws Exception {
        Path env = Path.of(System.getProperty("user.dir")).resolve("../deploy/ops/health-check.env.example").normalize();
        String text = Files.readString(env);
        assertTrue(text.contains(shippedModel()),
                "deploy/ops/health-check.env.example AWD_HC_ZDR_MODELS must name platform.intl.ppt-image-model");
    }
}
