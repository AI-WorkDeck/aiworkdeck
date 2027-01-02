// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.site;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Which site statistics are collected for and where they go, for the settings of real servers and computers, started with
 * their environment variables. Both belong together: nothing collected on one site reaches the official address of the
 * other, unless an operator of a server says so.
 */
class StatisticsSiteTest {

    private static final String CN = "https://www.aiworkdeck.com", INTL = "https://www.workdeck.ai", T = "/api/telemetry";

    @TempDir
    Path home;

    @Configuration
    static class Nothing { }

    /**
     * The international cloud backend in Singapore (deploy/cloud/README.md) with the statistics address set there on
     * 2026-12-23. 0.97.2 with these settings sends to https://www.workdeck.ai/api/telemetry.
     */
    @Test
    void theSingaporeServer() throws Exception {
        expect("intl", INTL + T, "cloud", "", "AI_ACCOUNT_BASE_URL", INTL, "AI_ACCOUNT_RESOLVED_SITE", "intl", "TELEMETRY_INGEST_URL", INTL + T);
        // the same without AI_ACCOUNT_RESOLVED_SITE: the account address says which site it is
        expect("intl", INTL + T, "cloud", "", "AI_ACCOUNT_BASE_URL", INTL, "TELEMETRY_INGEST_URL", INTL + T);
        // and as it was before that day, where 0.97.2 sends to the mainland
        expect("intl", INTL + T, "cloud", "", "AI_ACCOUNT_BASE_URL", INTL, "AI_ACCOUNT_RESOLVED_SITE", "intl");
        expect("intl", INTL + T, "cloud", "", "AI_ACCOUNT_BASE_URL", INTL);
    }

    /** The international case server (deploy/case/README.md). */
    @Test
    void theInternationalCaseServer() throws Exception {
        expect("intl", INTL + T, "case", "", "AI_ACCOUNT_BASE_URL", "https://workdeck.ai", "TELEMETRY_INGEST_URL", INTL + T);
        expect("intl", INTL + T, "case", "", "AI_ACCOUNT_BASE_URL", "https://workdeck.ai");
    }

    @Test
    void theMainlandServers() throws Exception {
        for (String profile : new String[]{"cloud", "case"}) {
            expect("cn", CN + T, profile, "");
            expect("cn", CN + T, profile, "", "AI_ACCOUNT_BASE_URL", CN, "TELEMETRY_INGEST_URL", CN + T);
        }
    }

    /** On a server the operator decides, also for the official address of the other site. */
    @Test
    void anAddressTheOperatorOfAServerSetsWins() throws Exception {
        for (String address : new String[]{"https://own.test/t", INTL + T, "https://WWW.workdeck.ai:443" + T + "/", CN + T}) {
            expect("cn", address, "cloud", "", "TELEMETRY_INGEST_URL", address);
            expect("intl", address, "cloud", "", "AI_ACCOUNT_BASE_URL", INTL, "TELEMETRY_INGEST_URL", address);
        }
    }

    /** On a computer the user chooses the site, so an official address, however it is written, follows that choice; an own address stays. */
    @ParameterizedTest
    @CsvSource({"https://www.aiworkdeck.com/api/telemetry", "https://www.aiworkdeck.com:443/api/telemetry", "HTTPS://WWW.AIWorkDeck.com/api/telemetry",
            "https://www.aiworkdeck.com/api/telemetry/", "https://www.aiworkdeck.com./api/telemetry", "https://WWW.aiworkdeck.com.:443/api/telemetry//"})
    void onAComputerAnOfficialAddressFollowsTheSite(String address) throws Exception {
        expect("cn", address, "desktop", "cn", "TELEMETRY_INGEST_URL", address);
        expect("intl", INTL + T, "desktop", "intl", "TELEMETRY_INGEST_URL", address);
        String other = address.replaceAll("(?i)aiworkdeck\\.com", "workdeck.ai");
        expect("cn", CN + T, "desktop", "cn", "TELEMETRY_INGEST_URL", other);
        expect("intl", other, "desktop", "intl", "TELEMETRY_INGEST_URL", other);
    }

    /** Not the official address: another scheme, port, host or path. */
    @ParameterizedTest
    @CsvSource({"https://own.test/api/telemetry", "http://www.aiworkdeck.com/api/telemetry", "https://www.aiworkdeck.com:8443/api/telemetry",
            "https://www.aiworkdeck.com.own.test/api/telemetry", "https://www.aiworkdeck.com/own/telemetry"})
    void anAddressOfItsOwnIsUsedAsItIs(String address) throws Exception {
        expect("cn", address, "desktop", "cn", "TELEMETRY_INGEST_URL", address);
        expect("intl", address, "desktop", "intl", "TELEMETRY_INGEST_URL", address);
    }

    private void expect(String site, String address, String profile, String chosen, String... variables) throws Exception {
        Map<String, Object> env = new HashMap<>();
        for (int i = 0; i < variables.length; i += 2) env.put(variables[i], variables[i + 1]);
        assertEquals(site + " " + address, start(profile, chosen, env), profile + (chosen.isEmpty() ? "" : ", site " + chosen) + " " + env);
    }

    private String start(String profile, String chosen, Map<String, Object> variables) throws Exception {
        Path dir = Files.createTempDirectory(home, "state");
        if (!chosen.isEmpty()) Files.writeString(dir.resolve("site.json"), "{\"site\":\"" + chosen + "\"}");
        Map<String, Object> env = new HashMap<>(variables);
        env.put("SECURITY_LICENSE_DIR", dir.toString());
        ConfigurableEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().replace(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                new SystemEnvironmentPropertySource(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, env));
        SpringApplication app = new SpringApplication(Nothing.class);
        app.setWebApplicationType(WebApplicationType.NONE);
        app.setLogStartupInfo(false);
        app.setBannerMode(org.springframework.boot.Banner.Mode.OFF);
        app.setRegisterShutdownHook(false);
        app.setEnvironment(environment);
        app.setAdditionalProfiles(profile);
        app.run("--awd.test.local-only=false").close(); // the addresses of an installed app
        SiteProfileService sites = new SiteProfileService(Boolean.parseBoolean(environment.getProperty("security.local-mode", "false")),
                environment.getProperty("ai.account.base-url"), environment.getProperty("ai.account.resolved-site", ""), dir.toString(),
                Binder.get(environment).bindOrCreate("ai.account", SiteProperties.class), false);
        sites.setEnvironment(environment);
        return sites.statisticsSite() + " " + sites.statisticsAddress(environment.getProperty("telemetry.ingest-url"));
    }
}
