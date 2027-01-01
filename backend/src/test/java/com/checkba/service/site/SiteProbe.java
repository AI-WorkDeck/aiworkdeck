// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.site;

import com.checkba.service.account.AccountService;
import com.checkba.service.ai.PluginMarketService;
import com.checkba.service.ai.PluginRevocationService;
import com.checkba.service.ai.PluginService;
import com.checkba.service.market.MarketPurchaseGate;
import com.checkba.service.mobile.MobileRelayClientService;
import com.checkba.service.pack.NativePackService;
import com.checkba.service.pack.PackProperties;
import com.checkba.testsupport.LocalAddressesEnvironmentPostProcessor;
import com.checkba.version.OfficialCloudService;
import org.mockito.Mockito;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Starts only the configuration, with given environment variables, and asks the real classes which addresses they use. */
final class SiteProbe {

    @Configuration
    static class Nothing { }

    final ConfigurableEnvironment environment;
    final SiteProfileService sites;
    private final MarketPurchaseGate gate;
    private final NativePackService packs;

    private Path dir;
    private String profile;
    private Map<String, String> variables;

    private SiteProbe(ConfigurableEnvironment environment) {
        this.environment = environment;
        Binder binder = Binder.get(environment);
        SiteProperties table = binder.bindOrCreate("ai.account", SiteProperties.class);
        sites = new SiteProfileService(Boolean.parseBoolean(environment.getProperty("security.local-mode", "false")),
                environment.getProperty("ai.account.base-url"), environment.getProperty("ai.account.resolved-site", ""),
                environment.getProperty("security.license.dir"), table,
                Boolean.parseBoolean(environment.getProperty("ai.account.legacy-install", "false")));
        sites.setEnvironment(environment);
        gate = new MarketPurchaseGate(Mockito.mock(AccountService.class), null);
        ReflectionTestUtils.setField(gate, "sites", sites);
        packs = new NativePackService(binder.bindOrCreate("ai.packs", PackProperties.class), "", "0.98.0");
        ReflectionTestUtils.setField(packs, "siteProfileService", sites);
    }

    static SiteProbe start(Path home, String profile, String site, Map<String, String> variables) throws Exception {
        Path dir = Files.createTempDirectory(home, "state");
        if (!site.isEmpty()) Files.writeString(dir.resolve("site.json"), "{\"site\":\"" + site + "\"}");
        return start(dir, profile, variables);
    }

    /** The app is closed and started again on the same computer. */
    SiteProbe restart() throws Exception {
        return start(dir, profile, variables);
    }

    private static SiteProbe start(Path dir, String profile, Map<String, String> variables) throws Exception {
        Map<String, Object> env = new HashMap<>(variables);
        env.put("SECURITY_LICENSE_DIR", dir.toString());
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().replace(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                new SystemEnvironmentPropertySource(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, env));
        // Like an installed app: the local addresses of the tests and the check only when asked for
        environment.getPropertySources().addFirst(new MapPropertySource("probe", Map.of(
                LocalAddressesEnvironmentPostProcessor.DEFAULTS, variables.getOrDefault("AWD_TEST_LOCAL_ADDRESSES", "false"),
                LocalAddressesEnvironmentPostProcessor.SWITCH, variables.getOrDefault("AWD_TEST_LOCAL_ONLY", "false"))));
        SpringApplication app = new SpringApplication(Nothing.class);
        app.setWebApplicationType(WebApplicationType.NONE);
        app.setLogStartupInfo(false);
        app.setBannerMode(org.springframework.boot.Banner.Mode.OFF);
        app.setRegisterShutdownHook(false);
        app.setEnvironment(environment);
        app.setAdditionalProfiles(profile);
        app.run().close();
        SiteProbe probe = new SiteProbe(environment);
        probe.dir = dir;
        probe.profile = profile;
        probe.variables = variables;
        return probe;
    }

    /** What the site switch does, up to signing out; false when the app refuses. */
    boolean switchTo(String site) {
        try {
            sites.persistSelection(site);
            return true;
        } catch (IllegalArgumentException refused) {
            return false;
        }
    }

    /** Where the app reads the list of withdrawn plugins, which it does by itself at every start. */
    List<String> readsOfTheWithdrawnPlugins() {
        List<String> read = new ArrayList<>();
        PluginMarketService market = new PluginMarketService(environment.getProperty("ai.plugins.registry-url"), "", "plugins", null, gate) {
            @Override
            protected String httpGet(String url) {
                read.add(url);
                return "[]";
            }
        };
        new PluginRevocationService(market, Mockito.mock(PluginService.class)).sync();
        return read;
    }

    Map<String, String> addresses() {
        Map<String, String> out = new TreeMap<>();
        String account = sites.baseUrl();
        out.put("account", account);
        out.put("site", sites.currentSite());
        out.put("plugins", String.valueOf(gate.registryUrl(environment.getProperty("ai.plugins.registry-url"), "plugins")));
        out.put("skills", String.valueOf(gate.registryUrl(environment.getProperty("ai.skills.registry-url"), "skills")));
        out.put("revoked", String.valueOf((Object) ReflectionTestUtils.invokeMethod(packs, "packsRevokedUrl")));
        out.put("packs", String.valueOf((Object) ReflectionTestUtils.invokeMethod(packs, "packBaseUrls")));
        out.put("statistics", sites.statisticsAddress(null));
        out.put("feedback", sites.feedbackAddress());
        out.put("case library", String.valueOf(new OfficialCloudService(environment.getProperty("cloud.collab.base-url", ""), account,
                null, null, null, sites).officialBaseUrl()));
        MobileRelayClientService relay = Mockito.mock(MobileRelayClientService.class, Mockito.CALLS_REAL_METHODS);
        ReflectionTestUtils.setField(relay, "configuredBaseUrl", environment.getProperty("mobile.relay.base-url", ""));
        ReflectionTestUtils.setField(relay, "localMode", Boolean.parseBoolean(environment.getProperty("security.local-mode", "false")));
        out.put("relay", String.valueOf((Object) ReflectionTestUtils.invokeMethod(relay, "relayBaseUrl", account)));
        return out;
    }
}
