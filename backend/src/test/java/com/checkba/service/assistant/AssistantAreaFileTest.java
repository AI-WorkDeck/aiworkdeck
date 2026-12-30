// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.assistant;

import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.core.io.ClassPathResource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;

/** The same service/entry tests on a disposable file database with the shipped desktop URL options. */
class AssistantAreaFileTest extends AssistantAreaTest {
    @DynamicPropertySource
    static void fileDatabase(DynamicPropertyRegistry registry) throws Exception {
        Path root = Path.of("target", "assistant-file-tests").toAbsolutePath();
        Files.createDirectories(root);
        Path data = Files.createTempDirectory(root, "case-");
        YamlPropertiesFactoryBean yaml = new YamlPropertiesFactoryBean();
        yaml.setResources(new ClassPathResource("application-desktop.yml"));
        String url = Objects.requireNonNull(yaml.getObject()).getProperty("spring.datasource.url")
                .replace("${awd.data-dir}", data.toString());
        registry.add("spring.datasource.url", () -> url);
    }
}
