// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.site;

import com.checkba.service.account.AccountEndpoint;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;

import java.net.ProxySelector;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * For tests only: with {@code awd.test.local-only=true} (AWD_TEST_LOCAL_ONLY) the backend refuses to start unless the
 * account server and every one of {@link OwnServices} is set to this computer. Set to nothing counts as not set, because
 * some services then use the official address. Only the feedback needs none while it is switched off.
 * It also uses no proxy, from the start on: a proxy looks names up itself and would reach an address written in the code.
 * The switch is off in every installed app and on every server. Runs after {@link SiteEnvironmentPostProcessor} (listed
 * behind it in spring.factories), so it sees the addresses the program will use.
 */
public class LocalOnlyEnvironmentPostProcessor implements EnvironmentPostProcessor, Ordered {

    static final String SWITCH = "awd.test.local-only";

    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE;
    }

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        if (!environment.getProperty(SWITCH, Boolean.class, false)) return;
        useNoProxy();
        check(environment, "已停止启动");
    }

    /** The other site has addresses of its own, so the same check runs before a switch; nothing has changed when it refuses. */
    static void checkSwitch(ConfigurableEnvironment environment, String siteId) {
        if (!environment.getProperty(SWITCH, Boolean.class, false)) return;
        check(SiteEnvironmentPostProcessor.afterSwitch(environment, siteId), "没有切换站点");
    }

    private static void check(ConfigurableEnvironment environment, String result) {
        List<OwnServices.Service> services = new ArrayList<>(List.of(new OwnServices.Service("官网账户", "ai.account.base-url", null)));
        services.addAll(OwnServices.ALL);
        List<String> missing = new ArrayList<>(), outside = new ArrayList<>();
        for (OwnServices.Service service : services) {
            if (service.switchKey() != null && !environment.getProperty(service.switchKey(), Boolean.class, true)) continue;
            List<String> used = OwnServices.addresses(environment, service.key());
            if (!used.isEmpty() && used.stream().allMatch(AccountEndpoint::isLoopback)) continue;
            List<String> set = OwnServices.set(environment, service.key());
            (set == null || set.isEmpty() ? missing : outside).add(line(service));
        }
        if (missing.isEmpty() && outside.isEmpty()) {
            String revoked = revokedPacks(environment);
            if (!revoked.isBlank() && !AccountEndpoint.isLoopback(revoked)) outside.add(line(OwnServices.REVOKED_PACKS));
        }
        if (missing.isEmpty() && outside.isEmpty()) return;
        throw new IllegalStateException("测试后端只许连本机（" + SWITCH + "），" + result + "。"
                + (missing.isEmpty() ? "" : "漏了没设：" + String.join("、", missing) + "。")
                + (outside.isEmpty() ? "" : "指到了外面：" + String.join("、", outside) + "。"));
    }

    /**
     * The list in use, which is not always the one that is set: the usual address of one site stands for "the list of the
     * user's site". The other services keep what is set, as the account server is none of a site by now.
     */
    private static String revokedPacks(ConfigurableEnvironment environment) {
        SiteProfileService sites = new SiteProfileService(environment.getProperty("security.local-mode", Boolean.class, false),
                environment.getProperty("ai.account.base-url"), environment.getProperty(SiteEnvironmentPostProcessor.RESOLVED_SITE_KEY, ""),
                "", Binder.get(environment).bindOrCreate("ai.account", SiteProperties.class));
        sites.setEnvironment(environment);
        return sites.revokedPacksAddress(null);
    }

    private static String line(OwnServices.Service service) {
        return service.name() + "（" + service.key().replaceAll("[.-]", "_").toUpperCase(Locale.ROOT) + "）";
    }

    /**
     * On macOS every JVM starts with the proxy of the system in these properties, whatever the launcher sets. Without them
     * SystemProxyRefresher stays idle, so none comes back later. On Windows the program follows the system by the selector.
     */
    private static void useNoProxy() {
        for (String scheme : new String[]{"http.proxy", "https.proxy", "ftp.proxy", "socksProxy"}) {
            System.clearProperty(scheme + "Host");
            System.clearProperty(scheme + "Port");
        }
        if (Boolean.getBoolean("java.net.useSystemProxies")) ProxySelector.setDefault(ProxySelector.of(null));
    }
}
