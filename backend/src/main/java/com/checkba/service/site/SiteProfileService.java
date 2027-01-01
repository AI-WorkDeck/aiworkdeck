// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.site;

import com.checkba.brand.BrandConfig;
import com.checkba.service.LangText;
import com.checkba.service.account.AccountEndpoint;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertyName;
import org.springframework.boot.context.properties.source.ConfigurationPropertySource;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.PropertySource;
import org.springframework.stereotype.Service;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 「当前站点」的唯一解析出口（双主站设计 §2.3）。
 *
 * <p>启动时的站点已由 {@link SiteEnvironmentPostProcessor} 解析并注入属性层，
 * 运行期账户与广场消费方再从本类读取当前站点，显式配置仍优先。
 * 本类负责两件属性层做不到的事：
 * <ol>
 *   <li>把站点**展示口径**（id、展示名、账户页地址）交给前端与错误文案；</li>
 *   <li>切站时改写 {@code site.json} 并让账户链路**当场**改指向
 *       （见 {@link #baseUrl()}，{@link SiteSwitchService} 是唯一调用方）。</li>
 * </ol>
 *
 * <h3>切站的生效范围</h3>
 * <ul>
 *   <li><b>当场生效</b>：账户连接、解锁门在线校验、平台 AI 通道取 key、官方案件库与插件/Skill 广场；</li>
 *   <li><b>统计上报</b>：同样当场跟随，之后的数据发往新站点（{@link #statisticsAddress}，自建地址原样使用）。
 *       每条数据只发给收集时所在的站点：旧站点没发完的留在本机，30 天内切回来再发，过期删除。</li>
 * </ul>
 */
@Service
@Slf4j
public class SiteProfileService {

    private static final String BUILTIN_SITE_ID = "cn";

    private final boolean localMode;
    private final SiteProperties properties;
    private final Path stateDir;

    /** {@code @Value} 拿到的**有效**账户基址：属性层已把站点解析结果算进去了。 */
    private final String configuredBaseUrl;

    /** 站点被显式钉住（环境变量/命令行覆盖，或团队服务器模式）时为 true，此时不许切站。 */
    private final boolean pinned;

    private volatile String currentSiteId;

    /** 站点由配置写明（服务器的 AI_ACCOUNT_RESOLVED_SITE），不是按默认站点报的。 */
    private final boolean siteStated;

    /** 随站点走的设置都在这里；切站时改写（{@link SiteEnvironmentPostProcessor#apply}）。null = 没有 Spring 环境。 */
    private ConfigurableEnvironment environment;

    /** 没有 site.json 的老安装（启动前本机已有数据库），视同已选默认站点。 */
    private final boolean legacyInstall;

    public SiteProfileService(
            @Value("${security.local-mode:false}") boolean localMode,
            @Value("${ai.account.base-url}") String configuredBaseUrl,
            @Value("${ai.account.resolved-site:}") String resolvedSite,
            @Value("${security.license.dir:${awd.data-dir}}") String stateDir,
            SiteProperties properties) {
        this(localMode, configuredBaseUrl, resolvedSite, stateDir, properties, false);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public SiteProfileService(
            @Value("${security.local-mode:false}") boolean localMode,
            @Value("${ai.account.base-url}") String configuredBaseUrl,
            @Value("${ai.account.resolved-site:}") String resolvedSite,
            @Value("${security.license.dir:${awd.data-dir}}") String stateDir,
            SiteProperties properties,
            @Value("${ai.account.legacy-install:false}") boolean legacyInstall) {
        this.legacyInstall = legacyInstall;
        this.localMode = localMode;
        this.properties = properties;
        this.stateDir = Path.of(stateDir);
        // 与 LicenseService / AccountService 共用同一条红线（https，回环 http 例外）
        this.configuredBaseUrl = AccountEndpoint.requireSecure(configuredBaseUrl);
        this.currentSiteId = resolveStartupSite(resolvedSite);
        this.siteStated = resolvedSite != null && !resolvedSite.isBlank();
        this.pinned = !localMode
                || !this.configuredBaseUrl.equals(profileOf(this.currentSiteId).baseUrl());
        // 启动强不变式：站点表里配的每个 base-url 都要过协议校验，
        // 否则用户切过去才发现配错，此时本地授权已经被清掉了
        properties.getSites().forEach((id, site) -> {
            if (site.isEnabled() && site.getBaseUrl() != null && !site.getBaseUrl().isBlank()) {
                AccountEndpoint.requireSecure(site.getBaseUrl());
            }
        });
        log.info("当前站点: {}（{}）", this.currentSiteId, pinned ? "已由配置钉定" : "可切换");
    }

    /**
     * 钉死在给定基址的实例，等价于「配置里写死了 {@code ai.account.base-url}」的团队服务器形态：
     * {@link #baseUrl()} 恒回该值、{@link #multiSite()} 恒 false、不能切站。
     *
     * <p>供单测与任何「站点无关」的内嵌场景直接构造 —— 它们关心的是基址，不是站点体系。
     * 协议校验照旧执行，所以「http 非回环地址必须拒绝」这条红线在这条路上一样成立。
     */
    public static SiteProfileService pinnedTo(String baseUrl) {
        return new SiteProfileService(false, baseUrl, "",
                System.getProperty("java.io.tmpdir"), new SiteProperties());
    }

    /** 只有 Spring 容器里的实例登记（同 AppLanguageService）；单测里直接构造的不影响别处。 */
    @jakarta.annotation.PostConstruct
    void registerForTexts() {
        com.checkba.service.account.TopUp.register(this::currentSite);
        logServicesThatAreOff();
    }

    void logServicesThatAreOff() {
        if (environment == null || !unknownServer(baseUrl())) return;
        for (OwnServices.Service service : OwnServices.ALL) {
            if (!OwnServices.addresses(environment, service.key()).isEmpty()) continue;
            if (service == OwnServices.FEEDBACK && !feedbackAddress().isEmpty()) continue;
            log.info("{}：没有设置，已关闭", service.name());
        }
    }

    // ==================== 读 ====================

    public String currentSite() {
        return currentSiteId;
    }

    public boolean isPinned() {
        return pinned;
    }

    /**
     * 用户是否已经选过站点（site.json 存在且有效），或站点由配置钉定（团队服务器、环境变量覆盖）。
     * 全新安装、还没选站的桌面端回 false：此时不能把匿名统计、插件广场、组件包检查等站点相关请求
     * 发到默认的国内站——国外用户的第一次启动不应先连大陆端点（0.91.0 发布前）。
     */
    /**
     * 这个地址能不能现在连：选过站，或者它根本不是任何站点的地址（本机/测试替身/自建源）。
     * 「没选站之前不发站点相关请求」拦的是默认落到站点上的请求，不拦显式指到别处的源。
     */
    public boolean mayContact(String url) {
        if (url == null || url.isBlank()) return false; // 品牌在这个站点没有这项服务
        if (siteChosen()) return true;
        String host = hostOf(url);
        if (host == null) return true;
        for (SiteProperties.Site site : properties.getSites().values()) {
            for (String u : java.util.Arrays.asList(site.getBaseUrl(), site.getRegistryBaseUrl(), site.getTelemetryIngestUrl())) {
                String h = hostOf(u);
                if (h != null && sameSite(host, h)) return false;
            }
        }
        return BrandConfig.get().webDomains().stream().noneMatch(domain -> sameSite(host, domain));
    }

    private static String hostOf(String url) {
        try {
            String h = url == null ? null : java.net.URI.create(url.trim()).getHost();
            return h == null ? null : h.toLowerCase(java.util.Locale.ROOT);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** www.example.com 与 example.com 算同一站点。 */
    private static boolean sameSite(String a, String b) {
        String x = a.startsWith("www.") ? a.substring(4) : a, y = b.startsWith("www.") ? b.substring(4) : b;
        return x.equals(y) || x.endsWith("." + y) || y.endsWith("." + x);
    }

    public boolean siteChosen() {
        if (pinned || !localMode || legacyInstall) return true;
        String site = SiteStateFile.read(stateDir).site();
        return site != null && !site.isBlank();
    }

    public SiteProfile profile() {
        return profileOf(currentSiteId);
    }

    /**
     * 这台电脑的账户地址指到了品牌不认识的服务器（测试或私有的）。官方的手机同步、案件库、反馈、统计与各目录
     * 都不属于它：没单独设地址的就关掉，不退回默认站点。服务器（非 local-mode）的地址由部署决定，不在此列。
     */
    public boolean unknownServer(String accountUrl) {
        return localMode && BrandConfig.get().declaredSiteOf(accountUrl) == null;
    }

    /** 反馈发往哪里（没有单独写 {@code feedback.upload.url} 时）；空 = 不发。 */
    public String feedbackAddress() {
        if (!unknownServer(baseUrl())) return profile().feedbackIngestUrl();
        List<String> set = environment == null ? null : OwnServices.set(environment, "ai.account.sites." + currentSiteId + ".feedback-ingest-url");
        return set == null || set.isEmpty() ? "" : set.get(0);
    }

    /**
     * 账户链路的基址。被钉住时恒用配置值（本地联调的 http://localhost:3000 靠这条生效）；
     * 否则用当前站点的值，切站后当场改指向。
     */
    public String baseUrl() {
        return pinned ? configuredBaseUrl : profile().baseUrl();
    }

    /**
     * 随站点走的设置（插件市场、Skill 市场、封禁表、统计见 {@link #statisticsAddress}）此刻的值。切站会改写配置（{@link #persistSelection}），
     * 所以用的时候来问，不要在启动时存下来。运维在环境变量里直接写死的值照旧优先。
     *
     * @param startup 没有 Spring 环境时（单测、内嵌场景）用的值
     */
    public String address(String key, String startup) {
        return environment == null ? startup : environment.getProperty(key, "");
    }

    /**
     * 匿名统计算在哪个站点名下：每条数据记的就是它。用户能切站的桌面端是当前站点；服务器是运维写明的站点，
     * 没写明时由账户地址决定（只设了国际站账户地址的服务器，{@link #currentSite()} 仍报默认站点）。
     */
    public String statisticsSite() {
        if (localMode || siteStated) return currentSiteId;
        String site = BrandConfig.get().declaredSiteOf(configuredBaseUrl);
        return site == null ? currentSiteId : site;
    }

    /**
     * {@link #statisticsSite()} 的统计发往哪里。
     * <ul>
     *   <li>自建地址：原样使用。</li>
     *   <li>某个站点的官方地址（写法不同也算，见 {@link BrandConfig#sameAddress}）：属于 statisticsSite 就原样使用；是另一个站点的就换成
     *       statisticsSite 的，一个站点的数据不发给另一个。</li>
     *   <li>例外：服务器的运维直接写了地址，或账户在品牌不认识的服务器上（{@link #unknownServer}），以写的为准。桌面端写的官方地址仍跟着用户选的站点走。</li>
     * </ul>
     */
    public String statisticsAddress(String startup) {
        String configured = address("telemetry.ingest-url", startup);
        if (configured == null || configured.isBlank() || unknownServer(baseUrl())
                || !localMode && isSetByOperator("telemetry.ingest-url")) return configured;
        String site = statisticsSite();
        for (String other : properties.getSites().keySet()) {
            if (!other.equals(site) && BrandConfig.sameAddress(configured, profileOf(other).telemetryIngestUrl())) {
                return profileOf(site).telemetryIngestUrl();
            }
        }
        return configured;
    }

    /** 组件包封禁表此刻的地址。某个站点的默认地址跟当前站走；自定义地址原样用。 */
    public String revokedPacksAddress(String startup) {
        String configured = address("ai.packs.revoked-url", startup);
        if (configured == null || configured.isBlank()) return configured;
        for (SiteProfile site : availableSites()) {
            String registry = site.registryBaseUrl();
            if (registry != null && !registry.isBlank() && configured.equals(trimTrailingSlash(registry) + "/packs/revoked")) {
                String current = profile().registryBaseUrl();
                return current == null || current.isBlank() ? "" : trimTrailingSlash(current) + "/packs/revoked";
            }
        }
        return configured;
    }

    /** 来自环境变量、命令行、系统属性或安装目录里的配置文件，而不是程序自带的 application*.yml。 */
    private boolean isSetByOperator(String key) {
        if (environment == null) return false;
        for (PropertySource<?> source : environment.getPropertySources()) {
            if (ConfigurationPropertySources.isAttachedConfigurationPropertySource(source)) continue;
            ConfigurationPropertySource values = ConfigurationPropertySource.from(source);
            if (values != null && values.getConfigurationProperty(ConfigurationPropertyName.of(key)) != null) {
                return !source.getName().contains("class path resource") && !source.getName().equals(SiteEnvironmentPostProcessor.PROPERTY_SOURCE_NAME);
            }
        }
        return false;
    }

    /**
     * 组件包下载源此刻的清单与顺序：账户所在站点的清单。运维直接写死的清单原样使用，只把本站自己的源排在前面
     * （0.91.0 起就这样，SiteOverridesTest 守着）。
     */
    public List<String> packSources(List<String> startup) {
        if (environment == null) return startup;
        List<String> configured = Binder.get(environment).bind("ai.packs.base-urls", Bindable.listOf(String.class)).orElse(List.of());
        String site = BrandConfig.get().declaredSiteOf(baseUrl());
        if (site == null) return configured; // a private or test account server
        for (String id : properties.getSites().keySet()) {
            if (!configured.isEmpty() && configured.equals(packsOf(id))) {
                configured = packsOf(site);
                break;
            }
        }
        if (configured.equals(BrandConfig.get().packs(site))) return configured;
        List<String> own = new ArrayList<>(), rest = new ArrayList<>();
        for (String url : configured) (BrandConfig.get().isOwnAddress(url, site) ? own : rest).add(url);
        own.addAll(rest);
        return own;
    }

    /** 按站点的覆盖（ai.account.sites.*）只在桌面端生效，服务器用品牌的清单。 */
    private List<String> packsOf(String siteId) {
        return localMode ? SiteAddresses.packs(environment, siteId) : BrandConfig.get().packs(siteId);
    }

    /** 可选：单测与内嵌场景直接 new，没有 Spring 环境。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setEnvironment(ConfigurableEnvironment environment) {
        this.environment = environment;
    }

    /** 当前站点展示名，用于错误文案与设置页。 */
    public String displayName() {
        return profile().displayName();
    }

    /** 可选站点（enabled 且配了 base-url）。被钉住或非 local-mode 时只回当前一个。 */
    public List<SiteProfile> availableSites() {
        if (pinned) return List.of(profile());
        List<SiteProfile> result = new ArrayList<>();
        for (Map.Entry<String, SiteProperties.Site> entry : properties.getSites().entrySet()) {
            SiteProperties.Site site = entry.getValue();
            if (site.isEnabled() && site.getBaseUrl() != null && !site.getBaseUrl().isBlank()) {
                result.add(profileOf(entry.getKey()));
            }
        }
        return result.isEmpty() ? List.of(profile()) : result;
    }

    /**
     * 是否处于「多站点」形态。为 false 时前端不渲染站点选择器，
     * 错误文案也不追加「可能是站点选错了」那一句 —— 单站产品说这句话只会让人困惑。
     */
    public boolean multiSite() {
        return availableSites().size() > 1;
    }

    /**
     * 该站点是否免于征求跨境传输的单独同意（站点表 {@code cross-border-consent: false}）。
     * 站点表里没有（团队服务器、老配置）时不免——默认要征求，只有明确配置才放开。
     */
    public boolean crossBorderConsentWaived(String siteId) {
        SiteProperties.Site site = siteId == null ? null : properties.getSites().get(siteId);
        return site != null && !site.isCrossBorderConsent();
    }

    /** 除当前站点外的其余可选站点。站点错配的引导文案用它点名「你要找的可能是这个」。 */
    public List<SiteProfile> otherSites() {
        return availableSites().stream().filter(s -> !s.id().equals(currentSiteId)).toList();
    }

    public SiteProfile profileOf(String siteId) {
        SiteProperties.Site site = siteId == null ? null : properties.getSites().get(siteId);
        if (site == null || site.getBaseUrl() == null || site.getBaseUrl().isBlank()) {
            // 站点表没配（老配置文件、单测直接 new 出来的场景）：用有效基址兜出一个站点，
            // 保证 profile() 永不返回 null，调用方不需要到处判空
            return new SiteProfile(BUILTIN_SITE_ID, BrandConfig.get().name(), configuredBaseUrl,
                    configuredBaseUrl + "/api/registry", configuredBaseUrl + "/api/telemetry",
                    configuredBaseUrl, "");
        }
        String base = trimTrailingSlash(site.getBaseUrl());
        return new SiteProfile(
                siteId,
                orDefault(site.getDisplayName(), BrandConfig.get().name()),
                base,
                SiteAddresses.registry(siteId, base, site.getRegistryBaseUrl()),
                orDefault(site.getTelemetryIngestUrl(), orDefault(BrandConfig.get().host(siteId, "telemetry"), "")),
                orDefault(site.getAccountPageUrl(), base),
                site.getFeedbackIngestUrl() == null ? "" : site.getFeedbackIngestUrl().trim());
    }

    // ==================== 写 ====================

    /**
     * 落盘站点选择并改写当前指向。
     *
     * <p><b>唯一合法调用方是 {@link SiteSwitchService}</b>：切站必须连带清掉旧站发来的
     * 授权票据、账户凭据、权益缓存与平台 AI 密钥，单独调本方法等于只换了指向、
     * 留下一堆在新站上必然 401 的旧凭据。
     *
     * @throws IllegalArgumentException 站点被钉住、id 未知或未启用
     */
    synchronized void persistSelection(String siteId) {
        if (pinned) {
            throw new IllegalArgumentException(LangText.of("当前部署已由配置指定站点，不能在应用内切换", "The current deployment has a pinned site in configuration and cannot be switched in-app"));
        }
        SiteProperties.Site site = siteId == null ? null : properties.getSites().get(siteId);
        if (site == null || !site.isEnabled() || site.getBaseUrl() == null || site.getBaseUrl().isBlank()) {
            throw new IllegalArgumentException(LangText.of("站点不存在或未启用：", "Site does not exist or is not enabled: ") + siteId);
        }
        if (environment != null) LocalOnlyEnvironmentPostProcessor.checkSwitch(environment, siteId); // tests only
        try {
            SiteStateFile.write(stateDir,
                    new SiteStateFile.State(siteId, Instant.now().toString(), "user",
                            environment == null ? null : SiteEnvironmentPostProcessor.fixed(environment)));
        } catch (Exception e) {
            throw new IllegalStateException(LangText.of("站点选择写入失败，请检查磁盘权限", "Failed to save site selection; please check disk permissions"), e);
        }
        if (environment != null) SiteEnvironmentPostProcessor.switchTo(environment, siteId);
        currentSiteId = siteId;
        log.info("站点已切换到: {}", siteId);
    }

    /**
     * 把「当前站点」记为已选（dev-board#1899）：只在还没有 site.json 时写，<b>不改当前指向</b>，
     * 所以不需要像 {@link #persistSelection} 那样连带清凭据，账户登录与启动补记可以直接调。
     *
     * <p>0.91.0–0.92.0 的漏洞：中文首装的预选站点恰好等于默认站点，切站接口对「切到当前站」直接返回，
     * site.json 从没写过，于是 {@link #siteChosen()} 一直为 false，组件包、封禁表、广场、统计与桌面更新检查全被拦。
     * 写盘失败只记日志：结果等于维持原状，不能因此让登录或启动失败。
     *
     * @return 这次是否写了 site.json
     */
    public synchronized boolean recordCurrentIfUnchosen(String chosenBy) {
        if (pinned || !localMode) return false;
        String existing = SiteStateFile.read(stateDir).site();
        if (existing != null && !existing.isBlank()) return false;
        SiteProperties.Site site = properties.getSites().get(currentSiteId);
        if (site == null || !site.isEnabled() || site.getBaseUrl() == null || site.getBaseUrl().isBlank()) return false;
        try {
            SiteStateFile.write(stateDir, new SiteStateFile.State(currentSiteId, Instant.now().toString(), chosenBy));
        } catch (Exception e) {
            log.warn("站点选择补记失败（{}）: {}", currentSiteId, e.getMessage());
            return false;
        }
        log.info("站点选择已记录: {}（{}）", currentSiteId, chosenBy);
        return true;
    }

    // ==================== 内部 ====================

    private String resolveStartupSite(String resolvedSite) {
        if (resolvedSite != null && !resolvedSite.isBlank()) {
            return resolvedSite;
        }
        // 属性层没注入（非 local-mode、或站点表为空）：按配置的默认站点报告
        String fallback = properties.getDefaultSite();
        return fallback == null || fallback.isBlank() ? BUILTIN_SITE_ID : fallback;
    }

    private static String trimTrailingSlash(String url) {
        if (url == null) return null;
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    private static String orDefault(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }
}
