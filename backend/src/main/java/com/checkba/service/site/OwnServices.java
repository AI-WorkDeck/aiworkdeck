// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.site;

import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.bind.PropertySourcesPlaceholdersResolver;
import org.springframework.boot.context.properties.source.ConfigurationPropertySource;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.PropertySource;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** The services on our own servers besides the account server, and who set their address. */
final class OwnServices {

    /**
     * @param name      for the log and the startup check
     * @param key       the setting of its address; a list for the packs
     * @param switchKey the setting that stops every request to it, null when there is none. The phone sync has a switch, but
     *                  the connection check in the settings contacts its server all the same
     */
    record Service(String name, String key, String switchKey) { }

    static final Service RELAY = new Service("手机同步", "mobile.relay.base-url", null);
    static final Service CASE_LIBRARY = new Service("案件库", "cloud.collab.base-url", null);
    static final Service FEEDBACK = new Service("反馈上传", "feedback.upload.url", "feedback.upload.enabled");
    static final Service STATISTICS = new Service("使用统计", "telemetry.ingest-url", null);
    static final Service PLUGINS = new Service("插件目录", "ai.plugins.registry-url", null);
    static final Service SKILLS = new Service("技能目录", "ai.skills.registry-url", null);
    static final Service PACKS = new Service("安装包目录", "ai.packs.base-urls", null);
    static final Service REVOKED_PACKS = new Service("安装包撤销名单", "ai.packs.revoked-url", null);

    static final List<Service> ALL = List.of(RELAY, CASE_LIBRARY, FEEDBACK, STATISTICS, PLUGINS, SKILLS, PACKS, REVOKED_PACKS);

    private static final Set<String> OURS = Set.of(SiteEnvironmentPostProcessor.PROPERTY_SOURCE_NAME, SiteEnvironmentPostProcessor.CLOSED_SOURCE_NAME);

    private OwnServices() { }

    /** The addresses in use, one or (packs) several; empty when there is none. */
    static List<String> addresses(ConfigurableEnvironment environment, String key) {
        return notBlank(Binder.get(environment), key);
    }

    /**
     * What somebody set outside the program: environment variable, command line, system property or a file in the
     * installation folder. Null when nobody set it; empty when it was set to nothing.
     */
    static List<String> set(ConfigurableEnvironment environment, String key) {
        List<ConfigurationPropertySource> sources = new ArrayList<>();
        for (PropertySource<?> source : environment.getPropertySources()) {
            if (ConfigurationPropertySources.isAttachedConfigurationPropertySource(source) || OURS.contains(source.getName())
                    || source.getName().contains("class path resource")) continue;
            ConfigurationPropertySource values = ConfigurationPropertySource.from(source);
            if (values != null) sources.add(values);
        }
        Binder binder = new Binder(sources, new PropertySourcesPlaceholdersResolver(environment));
        return binder.bind(key, Bindable.listOf(String.class)).isBound() ? notBlank(binder, key) : null;
    }

    private static List<String> notBlank(Binder binder, String key) {
        return binder.bind(key, Bindable.listOf(String.class)).orElse(List.of()).stream().filter(url -> url != null && !url.isBlank()).toList();
    }
}
