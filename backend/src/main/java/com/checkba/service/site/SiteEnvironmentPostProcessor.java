// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.site;

import com.checkba.brand.BrandConfig;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 把「当前站点」在**容器启动之前**灌进 Environment（双主站设计 §2.2）。
 *
 * <h3>为什么用 EnvironmentPostProcessor 而不是给每个消费方注入一个 Service</h3>
 * 站点相关的地址有四条，其中三条的消费方在 {@code service/ai/} 下
 * （{@code PluginMarketService}、{@code SkillProperties}、以及 telemetry 的上传服务）。
 * 在属性层解析，这些类一行都不用改——既避开了同期并行改造 AI 供应商体系的作用域，
 * 也让「新增一条站点相关地址」将来只需要在这里加一行映射。
 *
 * <h3>插在哪一层</h3>
 * 属性源插在 {@code systemEnvironment} **之后**，因此优先级为：
 * <pre>命令行 &gt; 系统属性 &gt; 环境变量 &gt; 本处注入 &gt; application.yml</pre>
 * 这个位置是刻意选的：
 * <ul>
 *   <li>要压过 {@code application.yml} 的默认值，否则站点选择根本不生效；</li>
 *   <li>又要输给环境变量，否则本地联调的 {@code AI_ACCOUNT_BASE_URL=http://localhost:3000}
 *       会被站点解析覆盖掉，官网契约就没有安全的验证场地了。</li>
 * </ul>
 *
 * <h3>三条不变式</h3>
 * <ol>
 *   <li><b>只在 local-mode 生效</b>。团队服务器与插件云后端面向哪个站是部署决策，
 *       由 yml/环境变量固定，不该被某个用户写下的 site.json 改掉。</li>
 *   <li><b>site.json 不存在时解析到 {@code ai.account.default-site}</b>（= cn），
 *       注入的值与 application.yml 里今天写死的值逐字相同 —— 存量安装行为零变化。</li>
 *   <li><b>任何异常都静默放弃注入</b>。站点是锦上添花，绝不能成为起不来的理由。</li>
 * </ol>
 */
public class SiteEnvironmentPostProcessor implements EnvironmentPostProcessor, Ordered {

    static final String PROPERTY_SOURCE_NAME = "awdSiteProfile";

    /** 站点 id 会被注入这个键，供 {@link SiteProfileService} 读取启动时的解析结果。 */
    static final String RESOLVED_SITE_KEY = "ai.account.resolved-site";

    @Override
    public int getOrder() {
        // ConfigDataEnvironmentPostProcessor 是 HIGHEST_PRECEDENCE + 10；
        // 排在它后面才能读到 application.yml 与 profile 里的值
        return Ordered.LOWEST_PRECEDENCE;
    }

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        try {
            apply(environment);
        } catch (Exception e) {
            // 起不来比站点错更糟。这里不打日志：日志系统此刻尚未初始化
        }
        closeUnset(environment);
    }

    /** 账户地址不属于任何站点时，没单独设地址的几项写成空（= 没有这项服务），排在站点的地址之前。 */
    static final String CLOSED_SOURCE_NAME = "awdClosedServices";

    /**
     * 账户地址指到品牌不认识的服务器（测试或私有的）时，统计、插件与技能目录、安装包目录没单独设就不连，
     * 不退回官方地址。单独设了的照设的用：总设置，其次站点表里的（{@code ai.account.sites.<id>.*}）。
     * 手机同步、案件库、反馈没有写进配置的默认值，由各自的服务按同一条规则关（{@link SiteProfileService#unknownServer}）。
     */
    private static void closeUnset(ConfigurableEnvironment environment) {
        String account = environment.getProperty("ai.account.base-url");
        if (!Boolean.parseBoolean(environment.getProperty("security.local-mode", "false"))
                || account == null || BrandConfig.get().declaredSiteOf(account) != null) {
            environment.getPropertySources().remove(CLOSED_SOURCE_NAME);
            return;
        }
        String siteId = environment.getProperty(RESOLVED_SITE_KEY, "");
        String site = "ai.account.sites." + siteId + ".";
        // 站点表里设了目录地址用它；只设了账户地址，目录就在那台服务器上。品牌自带的目录地址是官方的，这里不能用
        String registry = set(environment, site + "registry-base-url");
        if (!registry.isEmpty() || OwnServices.set(environment, site + "base-url") != null)
            registry = SiteAddresses.registry(siteId, environment.getProperty(site + "base-url"), registry);
        Map<String, Object> values = new LinkedHashMap<>();
        values.put(OwnServices.STATISTICS.key(), set(environment, site + "telemetry-ingest-url"));
        values.put(OwnServices.PLUGINS.key(), SiteAddresses.below(registry, "/plugins"));
        values.put(OwnServices.SKILLS.key(), SiteAddresses.below(registry, "/skills"));
        values.put(OwnServices.REVOKED_PACKS.key(), SiteAddresses.below(registry, "/packs/revoked"));
        values.put(OwnServices.PACKS.key(), set(environment, site + "packs-base-url"));
        values.replaceAll((key, address) -> OwnServices.set(environment, key) == null ? address : set(environment, key));
        put(environment, new MapPropertySource(CLOSED_SOURCE_NAME, values), false);
    }

    private static String set(ConfigurableEnvironment environment, String key) {
        List<String> set = OwnServices.set(environment, key);
        return set == null ? "" : String.join(",", set);
    }

    /** 启动时与切站后走同一段：把所选站点的地址放进配置，切站后的状态因此与在该站点上重新启动一致。 */
    static void apply(ConfigurableEnvironment environment) {
        if (!Boolean.parseBoolean(environment.getProperty("security.local-mode", "false"))) {
            return;
        }
        String siteId = resolveSiteId(environment);
        if (siteId != null) apply(environment, siteId);
    }

    private static void apply(ConfigurableEnvironment environment, String siteId) {
        boolean legacy = legacyInstall(environment);
        if (environment.getProperty("ai.account.sites." + siteId + ".base-url") == null) return; // 站点表没配，别插一个空源

        Map<String, Object> values = new LinkedHashMap<>();
        values.put(RESOLVED_SITE_KEY, siteId);
        if (legacy) values.put(LEGACY_INSTALL_KEY, "true");
        values.putAll(SiteAddresses.of(environment, siteId));

        MutablePropertySources sources = environment.getPropertySources();
        put(environment, new MapPropertySource(PROPERTY_SOURCE_NAME, values), false);

        String insteadOf = SiteStateFile.read(stateDir(environment)).insteadOf();
        if (insteadOf != null && insteadOf.equals(fixed(environment))) {
            choose(environment, siteId);
        }
    }

    /** 用户在应用里选了站点，而账户地址另被写死时：选中站点的地址放在写死的之前。 */
    private static final String CHOICE_SOURCE_NAME = "awdSiteChoice";

    /**
     * 用户切站：先按新站点重算全部地址，再让账户地址与站点跟着用户的选择走，写死的账户地址不能把其中一半拉回去。
     * 只在允许切站时调用（{@link SiteProfileService#isPinned()} 为 false）。
     */
    static void switchTo(ConfigurableEnvironment environment, String siteId) {
        apply(environment, siteId);
        choose(environment, siteId);
        closeUnset(environment);
    }

    /** The configuration as it will be after the switch, without touching the one in use. */
    static ConfigurableEnvironment afterSwitch(ConfigurableEnvironment environment, String siteId) {
        StandardEnvironment after = new StandardEnvironment();
        after.getPropertySources().forEach(source -> after.getPropertySources().remove(source.getName()));
        for (PropertySource<?> source : environment.getPropertySources()) {
            if (!ConfigurationPropertySources.isAttachedConfigurationPropertySource(source)) after.getPropertySources().addLast(source);
        }
        ConfigurationPropertySources.attach(after);
        switchTo(after, siteId);
        return after;
    }

    private static void choose(ConfigurableEnvironment environment, String siteId) {
        put(environment, new MapPropertySource(CHOICE_SOURCE_NAME, Map.of(RESOLVED_SITE_KEY, siteId,
                "ai.account.base-url", environment.getProperty("ai.account.sites." + siteId + ".base-url", ""))), true);
    }

    /** 运维写死的账户地址与站点，写成一个字符串供 site.json 记下（{@link SiteStateFile.State#insteadOf}）；都没写死为 null。 */
    static String fixed(ConfigurableEnvironment environment) {
        String address = fixed(environment, "ai.account.base-url"), site = fixed(environment, RESOLVED_SITE_KEY);
        return address == null && site == null ? null : (address == null ? "" : address) + " " + (site == null ? "" : site);
    }

    /** 来自环境变量、命令行、系统属性的值；没有为 null。 */
    private static String fixed(ConfigurableEnvironment environment, String key) {
        for (PropertySource<?> source : environment.getPropertySources()) {
            if (source.getName().equals(PROPERTY_SOURCE_NAME)) return null;
            if (source.getName().equals(CHOICE_SOURCE_NAME) || ConfigurationPropertySources.isAttachedConfigurationPropertySource(source)) continue;
            Object value = source.getProperty(key);
            if (value != null && !value.toString().isBlank()) return value.toString();
        }
        return null;
    }

    /** 放进配置；已经在时一步换掉，读取的一方看不到中间状态。 */
    private static void put(ConfigurableEnvironment environment, MapPropertySource source, boolean first) {
        MutablePropertySources sources = environment.getPropertySources();
        String systemEnv = StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME;
        if (sources.contains(source.getName())) sources.replace(source.getName(), source);
        else if (first) sources.addFirst(source);
        else if (sources.contains(systemEnv)) sources.addAfter(systemEnv, source);
        else sources.addLast(source);
    }

    /** 0.91.0：没有 site.json、但本机已有数据库的老安装（不是第一次启动）。 */
    static final String LEGACY_INSTALL_KEY = "ai.account.legacy-install";

    /**
     * 0.91.0：老安装从没写过 site.json（一直用默认国内站、没点过站点切换）。这里只<b>判定</b>、不写盘：
     * 在容器起来之前看一眼本机数据库在不在，记成一个属性，{@link SiteProfileService#siteChosen()} 据此把老安装
     * 当作已选默认站点。这样「没选站之前不发站点相关请求」只拦全新安装。
     */
    private static boolean legacyInstall(ConfigurableEnvironment environment) {
        Path dir = stateDir(environment);
        return SiteStateFile.read(dir).site() == null && java.nio.file.Files.exists(dir.resolve("local.mv.db"));
    }

    /** site.json 的选择优先，其次 default-site；解析出的站点必须存在且 enabled。 */
    private static String resolveSiteId(ConfigurableEnvironment environment) {
        String chosen = SiteStateFile.read(stateDir(environment)).site();
        String fallback = orDefault(environment.getProperty("ai.account.default-site"), "cn");
        if (chosen != null && isEnabled(environment, chosen)) return chosen;
        return isEnabled(environment, fallback) ? fallback : null;
    }

    private static boolean isEnabled(ConfigurableEnvironment environment, String siteId) {
        String prefix = "ai.account.sites." + siteId + ".";
        String baseUrl = environment.getProperty(prefix + "base-url");
        if (baseUrl == null || baseUrl.isBlank()) return false;
        return Boolean.parseBoolean(environment.getProperty(prefix + "enabled", "true"));
    }

    /** 与 {@code @Value("${security.license.dir:${awd.data-dir}}")} 的默认值保持一致。 */
    private static Path stateDir(ConfigurableEnvironment environment) {
        String dir = environment.getProperty("security.license.dir");
        if (dir == null || dir.isBlank()) {
            return BrandConfig.get().dataDir();
        }
        return Path.of(dir);
    }

    private static String orDefault(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }
}
