// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.config.AiModelProperties;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.ollama.OllamaChatModel;
import dev.langchain4j.model.openai.OpenAiChatModel;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * ChatModel 工厂类。
 * 负责根据前端传入的 model 参数动态构建或从缓存获取 ChatLanguageModel 实例。
 * 支持三档供应商：AWD_CLOUD（平台通道）、OPENROUTER（自备 Key）、OLLAMA（本地/实验）。
 *
 * <p>判定顺序是刻意设计并被 {@code ChatModelFactoryTest} 固化的：
 * 平台通道短路 → 白名单短路 → provider 分流。不要调整顺序——
 * 「选了 Ollama 却打到 OpenRouter」这类问题靠「前端模型集随 provider 变」解决，
 * 不靠在这里加判断（那会让平台通道的便宜模型落到用户自己的 BYOK key 上）。
 */
@Service
@RequiredArgsConstructor
public class ChatModelFactory {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(ChatModelFactory.class);

    @org.springframework.beans.factory.annotation.Value("${security.local-mode:false}")
    private boolean localMode;

    /** 本地开发模拟模型开关；只允许 dev profile 打开，由 MockAiGuard 在启动期把关。 */
    @org.springframework.beans.factory.annotation.Value("${ai.mock.enabled:false}")
    private boolean mockAi;

    private final AiModelProperties aiModelProperties;
    private final com.checkba.service.SystemSettingService systemSettingService;
    private final PlatformAiChannel platformAiChannel;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private PlatformModelCatalog platformModelCatalog;
    /** 平台通道的跨境同意运行时闸（问题 130）。字段注入：本类构造器由 Lombok 生成，测试里有手工 new 的实例。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private CrossBorderConsentService crossBorderConsent;

    /** The user's own AI account (dev-board#2863). Field-injected: tests build this class by hand; null = official only. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.service.ai.own.OwnAiRouting ownAiRouting;

    void setOwnAiRoutingForTest(com.checkba.service.ai.own.OwnAiRouting routing) { this.ownAiRouting = routing; }

    private boolean ownAccountSelected() {
        return ownAiRouting != null && ownAiRouting.active();
    }

    /**
     * Requests made now go to the user's own AI account. False inside {@link #official}: a feature that always
     * uses official AI, or one the user has just allowed to use it once.
     */
    public boolean usesOwnAccount() {
        return resolveProvider() == AiModelProperties.Provider.OWN_ACCOUNT;
    }

    /** The own account can only answer questions (a model service on this computer): no tools. */
    public boolean ownAccountAskOnly() {
        return usesOwnAccount() && ownAiRouting.askOnly();
    }

    /** Id of the selected own account; also for one this version does not know. */
    public String ownAccountProviderId() { return ownAiRouting.activeProviderId(); }

    /** 用的是用户自己的包月套餐（没有单价），不是按量计费的密钥 */
    public boolean ownAccountIsPlan() { return usesOwnAccount() && ownAiRouting.isActivePlan(); }

    public String ownAccountDisplayName() {
        return ownAiRouting.activeProvider().map(com.checkba.service.ai.own.OwnAiProvider::displayName).orElse("");
    }

    /** Models the user can pick on the own account; empty for an unknown account. */
    public java.util.List<com.checkba.service.ai.own.OwnAiProvider.ModelOption> ownAccountModels() {
        return ownAiRouting.selectableModels();
    }

    /** Runs {@code action} against official AI whatever account is selected. Only for features that always bill official AI. */
    private static <T> T official(java.util.function.Supplier<T> action) {
        return com.checkba.service.ai.own.OfficialImagePermits.callAuthorizedOfficial(action);
    }

    /** May this model be saved as the official default/helper model; the own account in use does not matter. */
    public boolean isSavableOfficialModel(String id) {
        return official(() -> usesProviderCatalog() ? isAvailableModel(id) : AllowedModels.isAllowed(id));
    }

    public boolean isDomesticPlatform() {
        return resolveProvider() == AiModelProperties.Provider.AWD_CLOUD && platformAiChannel.isBailian();
    }

    public boolean usesProviderCatalog() {
        return platformModelCatalog != null && resolveProvider() == AiModelProperties.Provider.AWD_CLOUD;
    }

    /** International platform policy (platform.intl). Field-injected: tests build this class by hand. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.config.PlatformIntlProperties platformIntlProperties;

    void setPlatformIntlPropertiesForTest(com.checkba.config.PlatformIntlProperties p) { this.platformIntlProperties = p; }

    com.checkba.config.PlatformIntlProperties intlProps() {
        return platformIntlProperties != null ? platformIntlProperties : com.checkba.config.PlatformIntlProperties.defaults();
    }

    /**
     * The international platform channel: AWD_CLOUD with an OpenRouter key (not Bailian). Every request on it carries
     * zdr, data_collection=deny, the model's allow-list and the never-use list (platform.intl).
     */
    public boolean intlPlatform() {
        return resolveProvider() == AiModelProperties.Provider.AWD_CLOUD && !platformAiChannel.isBailian();
    }

    /** The website's list of offered models. Field-injected; null = only {@code platform.intl.unserved-models} is left out. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private PlatformOfferedModels offeredModels;

    void setOfferedModelsForTest(PlatformOfferedModels m) { this.offeredModels = m; }

    /** Standard prices for {@code provider.max_price} on the intl channel. Field-injected; null = no cap. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private OpenRouterStandardPrices standardPrices;

    void setStandardPricesForTest(OpenRouterStandardPrices p) { this.standardPrices = p; }

    /**
     * Intl platform requests to OpenRouter ask for the standard tier and are capped at the model's standard price. Every
     * other channel is left alone.
     */
    private OpenRouterStreamingChatModel atStandardPrice(OpenRouterStreamingChatModel model, String baseUrl,
                                                        boolean intl) {
        if (!intl || !acceptsProviderRouting(baseUrl)) return model;
        return model.withStandardPrices(standardPrices).withStandardTier();
    }

    /** AI PPT / image-asset model on the intl platform channel (platform.intl.ppt-image-model). */
    public String intlPptImageModel() {
        String m = intlProps().getPptImageModel();
        return m == null || m.isBlank() ? com.checkba.config.PlatformIntlProperties.defaults().getPptImageModel() : m.trim();
    }

    /** Model the intl ToS safety net switches to: the catalogue default (already the intl default after filtering). */
    public String intlDefaultModel() {
        if (platformModelCatalog != null) {
            try { return platformModelCatalog.current().defaultModel(); } catch (RuntimeException ignored) { }
        }
        return intlProps().getDefaultModel();
    }

    /**
     * No host the international platform may use serves this model, by our settings or the website's list
     * ({@link PlatformOfferedModels}, dev-board#2286): it is left out of the model lists and never the default
     * (dev-board#2835). Own key, China site and firm gateway are not affected; neither are internal calls
     * that name a model.
     * A stored choice of such a model falls back to the site default in chat; a standing assignment is paused instead ({@link #requireAssignmentModel}).
     */
    public boolean notOffered(String modelId) {
        if (intlProps().isUnserved(modelId)) return offersByList();
        if (offeredModels == null || !offeredModels.lacks(modelId) || !offersByList()) return false;
        try { return platformModelCatalog == null || platformModelCatalog.leavesOut(modelId); }
        catch (RuntimeException unreadable) { return true; } // the list alone decides
    }

    /** Chat: this picked model runs as the default because we do not offer it. False where the region rule hides it: that stays silent. */
    public boolean pickReplaced(String modelId) {
        return modelId != null && !modelId.isBlank() && !"default".equals(modelId) && !SmartModelRouter.isAutoModel(modelId)
                && !usesOwnAccount() && regionPolicy().allowsPlatform(modelId) && notOffered(modelId);
    }

    /** Vendors whose models the region rule hides here, as in the model ids ({@code anthropic}): the picker keeps quiet about these only. */
    public java.util.List<String> regionHiddenVendors() {
        return java.util.stream.Stream.of(AiRegionPolicy.Family.values()).map(f -> f.name().toLowerCase(java.util.Locale.ROOT))
                .filter(v -> regionPolicy().platform(v + "/any") == AiRegionPolicy.Verdict.REGION).toList();
    }

    /** The international platform channel of a normal account: the only one whose models we pick from OpenRouter's full list. */
    private boolean offersByList() { return intlPlatform() && !firmGateway(); }

    /**
     * For the model menu: what the website's list, read again when due, leaves of the catalogue; null without a list and on
     * every other channel. Ask it before {@link #notOffered}, which looks up the channel for each model it leaves out.
     */
    public PlatformOfferedModels.Offer offeredForMenu() {
        if (offeredModels == null || !offersByList()) return null;
        offeredModels.refreshForMenu();
        return platformModelCatalog.offered(platformModelCatalog.current());
    }

    /** A firm account goes through the website gateway on either site; {@link #intlPlatform()} only looks at the site. */
    private boolean firmGateway() {
        try {
            var connection = platformAiChannel.connection();
            return connection != null && connection.bailian();
        } catch (RuntimeException e) {
            return false; // no account or no key yet: the public list applies
        }
    }

    /** True when platform AI calls go through our website gateway (China site or international firm gateway), not direct to OpenRouter (dev-board#3172). */
    public boolean usesWebsiteGateway() {
        return isDomesticPlatform() || (resolveProvider() == AiModelProperties.Provider.AWD_CLOUD && firmGateway());
    }

    static boolean isWebsiteGatewayKey(String apiKey) {
        return apiKey != null && apiKey.startsWith("awdai_");
    }

    /**
     * Connection-scoped gateway check: inspects the actual model object used to send a request
     * so callers never re-query account state after a failure (dev-board#3172).
     */
    public static boolean isWebsiteGateway(Object model) {
        if (model == null) return false;
        if (model instanceof PlatformChatModel pcm) return isWebsiteGateway(pcm.model());
        if (model instanceof DsmlSafeChatModel dsml) return isWebsiteGateway(DsmlSafeChatModel.unwrap(dsml));
        if (model instanceof StreamBackedChatModel sb) return isWebsiteGateway(sb.streamingDelegate());
        if (model instanceof OpenRouterStreamingChatModel or) return or.isWebsiteGateway();
        return model instanceof WebsiteGatewayModel;
    }

    private String offeredOrDefault(String resolved) {
        return notOffered(resolved) ? platformModelCatalog.current().defaultModel() : resolved;
    }

    public PlatformModelCatalog.Catalog platformCatalog() { return platformModelCatalog.current(); }
    /** 按这个编号实际会运行的模型的显示名（与模型选择器同一来源），不联网；说不准时返回 null。 */
    public String knownModelName(String id) {
        if (usesOwnAccount()) return ownModelName(id);
        if (usesProviderCatalog()) {
            String name = platformModelCatalog.knownName(id);
            if (name != null) return name;
            // 目录还没读到，而这个编号会被换成默认模型：不写一个不会运行的名字
            var read = platformModelCatalog.known();
            boolean gateway = read == null ? platformAiChannel.isBailian() : "bailian".equals(read.provider());
            if (!gateway && !regionPolicy().allowsPlatform(id)) return null;
        } else {
            id = resolveEffectiveModelId(id);   // 本地模型等：不看编号，跑的是这个
        }
        AllowedModels known = AllowedModels.fromId(id);
        return known == null ? id : known.getDisplayName();
    }

    /** 自己的 AI 账户：模型名单里有名字就用它，否则「账户名 · 编号」；自定义服务没有名单（dev-board#2863）。只读本机，不联网。 */
    private String ownModelName(String id) {
        String model;
        try {
            model = ownAiRouting.modelFor(id);
        } catch (com.checkba.service.ai.own.OwnAiException noModelYet) {
            return null;   // 说不准会用哪个
        }
        return ownAiRouting.selectableModels().stream()
                .filter(m -> m.id().equals(model) && m.name() != null && !m.name().isBlank() && !m.name().equals(model))
                .map(com.checkba.service.ai.own.OwnAiProvider.ModelOption::name)
                .findFirst().orElseGet(() -> ownAccountDisplayName() + " · " + model);
    }

    /**
     * 交办存的模型确定不提供（dev-board#2817）。按账户实际走的网关判断，不看站点：百炼网关（国内站、任一站点的团队账户）
     * 看它自己的目录，国际站平台通道看配置和刚取到的官网清单（旧清单、与目录对不上的清单都不算数，不因此停交办）。升级时的一次性清空与运行前的暂停共用这一处。
     * 空与 auto 不算；用本地模型或自备 Key 时都不算。没登录、目录读不到或读不全时抛出，不猜。
     */
    public boolean assignmentModelNotOffered(String id) {
        if (id == null || id.isBlank() || SmartModelRouter.isAutoModel(id) || !usesProviderCatalog()) return false;
        return platformAiChannel.connection().bailian()
                ? platformModelCatalog.gatewayLacks(AllowedModels.canonicalModelId(id))
                : intlPlatform() && (intlProps().isUnserved(id) || offeredModels != null && offeredModels.certainlyLacks(id)
                        && platformModelCatalog.offeredListFits());
    }

    /** 现在能确定 {@link #assignmentModelNotOffered} 的答案，否则抛出。国际站平台通道看配置，不需要目录；没登录时抛出。 */
    public void requireCertainModelOffer() {
        if (platformAiChannel.connection().bailian()) platformModelCatalog.requireCertain();
    }

    /**
     * 交办运行前：不提供的不悄悄换成默认模型、也不发请求，按「模型已不可用」停下。普通对话不走这里。
     *
     * @return true：旧交办的升级改动（AssignmentModelUpgrade）还没做完，不许因升级暂停，这一次用默认模型
     */
    public boolean requireAssignmentModel(String id) {
        if (!assignmentModelNotOffered(id)) return false;
        if (systemSettingService.get(com.checkba.service.assignment.AssignmentModelUpgrade.DONE_KEY, null) == null) return true;
        throw PlatformModelCatalog.unavailable();
    }
    /** May this model be picked and saved in the settings. */
    public boolean isAvailableModel(String id) {
        if (usesOwnAccount()) return ownAiRouting.activeProvider().map(p -> p.supportsModel(id)).orElse(false);
        if (!usesProviderCatalog()) return AllowedModels.isAllowed(id);
        if (notOffered(id)) return false;
        // Existing legal OpenRouter selections remain saveable during domestic migration.
        if (isDomesticPlatform() && AllowedModels.isAllowed(id)) {
            return platformModelCatalog.model(platformModelCatalog.resolve(id)) != null;
        }
        return platformModelCatalog.contains(id);
    }
    private boolean canResolvePlatformCatalog() {
        return usesProviderCatalog() && platformAiChannel.availableFor(PlatformAiUserScope.current());
    }
    private String platformBaseUrl(PlatformAiKeyService.Resolved connection) {
        return connection.bailian() ? connection.baseUrl() : aiModelProperties.getOpenRouter().getBaseUrl();
    }
    public String platformFailover(java.util.List<String> candidates, String current, java.util.Set<String> tried, boolean vision) {
        // 换家不许绕过同意；正在用留在内地的模型（自动选择都是）时，有同意也不悄悄换到可能离开的
        boolean stay = platformAiChannel.isBailian()
                && (platformModelCatalog.staysInMainland(current) || consentMissing(PlatformAiUserScope.current()));
        java.util.Set<String> skip = new java.util.HashSet<>(tried);
        String next;
        do {
            next = platformModelCatalog.failover(candidates, current, skip, vision);
        } while (next != null && stay && !platformModelCatalog.staysInMainland(next) && skip.add(next.toLowerCase(java.util.Locale.ROOT)));
        return next != null && stay && !platformModelCatalog.staysInMainland(next) ? null : next;
    }
    /** Chat: a saved or picked model this site no longer offers becomes the site default, as in the picker. */
    public SmartModelRouter.RouteDecision adaptPlatformRoute(SmartModelRouter.RouteDecision route, boolean vision) {
        return adaptPlatformRoute(route, vision, false);
    }

    /**
     * @param assignmentRun a standing assignment's run: its stored model is never replaced because we do not offer it, nor
     *                      because the gateway's list changed after the guard ({@link PlatformModelCatalog#resolveModel})
     */
    public SmartModelRouter.RouteDecision adaptPlatformRoute(SmartModelRouter.RouteDecision route, boolean vision,
                                                             boolean assignmentRun) {
        if (!usesProviderCatalog()) return route;
        if (offeredModels != null && offersByList()) offeredModels.refreshSoon();
        if (route.routed()) {
            // 自动选择只用留在内地的模型；名单为空（阿里云还没确认）时照旧
            var chosen = platformModelCatalog.adapt(route, vision);
            String mainland = !platformAiChannel.isBailian() || platformModelCatalog.staysInMainland(chosen.effectiveModelId()) ? null
                    : platformModelCatalog.mainlandInsteadOf(chosen.effectiveModelId(), vision);
            // 自动选择说好只用留在内地的模型：有名单却没有一个能读图的，就请用户自己选，不悄悄用别的
            if (mainland == null && vision && platformAiChannel.isBailian() && !platformModelCatalog.staysInMainland(chosen.effectiveModelId())
                    && platformModelCatalog.mainlandInsteadOf(null) != null) {
                throw new com.checkba.service.account.AccountException(com.checkba.service.account.AccountException.Kind.CONFLICT,
                        com.checkba.service.LangText.of("「自动」只用留在中国内地的模型，其中暂时没有能读图片的。请手动选择一个能读图的模型后再发送。",
                                "Auto uses only models that stay in mainland China, and none of them can read images right now. Choose a model that can read images, then send again."));
            }
            return mainland == null ? chosen : new SmartModelRouter.RouteDecision(chosen.requestedModel(), mainland,
                    platformModelCatalog.model(mainland).name(), chosen.tier(), chosen.reasoningEffort(), true);
        }
        String id = !assignmentRun && notOffered(route.effectiveModelId()) ? null : route.effectiveModelId(); // null: the default
        if (id == null || id.isBlank() || "default".equals(id)) id = mainAnswerModel(); // still null: the old default
        var model = platformModelCatalog.resolveModel(id, assignmentRun);
        String allowed = withConsent(model.id());
        if (!allowed.equals(model.id())) model = platformModelCatalog.model(allowed);
        return new SmartModelRouter.RouteDecision(route.requestedModel(), model.id(), model.name(),
                route.tier(), route.reasoningEffort(), false);
    }

    /** 平台通道的余额闸：登录且确认正余额才可发起外部付费调用。 */
    private final PlatformCreditsGate platformCreditsGate;
    private final PlatformUsageAccountant usageAccountant;
    /**
     * 辅助模型 ID 的解析器。**模型 ID 的解析只许有这一处**——记账侧
     * （{@code TokenUsageService.recordUsage} 需要模型 ID）与这里（需要模型实例）
     * 各读一遍同一个 setting 键，是本仓反复踩过的「两份口径」坑：
     * 一旦漂移就会出现「记的是 A、实际调的是 B」的错账，而且要到月底看账单才发现。
     */
    private final AuxModelResolver auxModelResolver;
    // 埋点：真实落地的 provider/model（请求传入的 modelId 可能被白名单改写，必须在 factory 记）
    // 放在末位：本仓的构造器约定是埋点参数排最后（AgentOrchestrator 同款）
    private final com.checkba.service.telemetry.TelemetryService telemetryService;

    /**
     * 存量 DB 迁移：GEMINI 档已下线，但用户库里的 ai.activeProvider 可能还存着它。
     *
     * <p>不迁移的话 {@link #resolveProvider()} 只会 warn 一句然后回退 yml 的静态配置——
     * 用户的选择被静默改变、设置页显示的又是另一回事，属于查不出来的那类问题。
     * 这里改写成 OLLAMA（三档里唯一不需要额外密钥的落点），幂等：值不是 GEMINI 就什么都不做。
     */
    @org.springframework.context.event.EventListener(
            org.springframework.boot.context.event.ApplicationReadyEvent.class)
    public void migrateRetiredGeminiProvider() {
        String active = systemSettingService.get("ai.activeProvider", null);
        if (active == null || !"GEMINI".equalsIgnoreCase(active.trim())) {
            return;
        }
        systemSettingService.set("ai.activeProvider", AiModelProperties.Provider.OLLAMA.name());
        clearCache();
        log.warn("检测到已下线的 AI 供应商 GEMINI，已迁移为 OLLAMA（本地/实验档）。"
                + "Gemini 系列模型现在由 OpenRouter 通道提供，可在设置页重新选择供应商与模型");
    }

    /** 埋点：模型实际使用（含缓存命中，反映每次调用的真实分布） */
    private void recordModelUse(String provider, String model, boolean streaming) {
        // a custom service's model name is the user's own text: never recorded
        if (AiModelProperties.Provider.OWN_ACCOUNT.name().equals(provider) && ownAiRouting != null
                && ownAiRouting.activeProvider().filter(p -> p != com.checkba.service.ai.own.OwnAiProvider.CUSTOM).isEmpty()) {
            model = "custom";
        }
        telemetryService.record("ai.model", java.util.Map.of(
                "provider", provider,
                "targetModel", model == null ? "" : model,
                "streaming", streaming));
    }

    /**
     * 缓存上限。平台通道的缓存键含密钥指纹，per-user 化之后条目数从 O(模型数) 变成
     * O(用户数×模型数)——多租户下无界 Map 就是内存泄漏，这里按访问顺序淘汰。
     */
    private static final int MODEL_CACHE_MAX = 64;

    private static <V> Map<String, V> boundedCache() {
        return java.util.Collections.synchronizedMap(
                new java.util.LinkedHashMap<>(16, 0.75f, true) {
                    @Override
                    protected boolean removeEldestEntry(Map.Entry<String, V> eldest) {
                        return size() > MODEL_CACHE_MAX;
                    }
                });
    }

    // 缓存: key = provider + ":" + modelName（平台通道另含密钥指纹）
    private final Map<String, ChatLanguageModel> modelCache = boundedCache();

    /**
     * 解析当前生效的供应商：优先读管理后台/向导写入 system_setting 的 ai.activeProvider，
     * 未配置或值非法时回退 application.yml 的静态配置。
     */
    public AiModelProperties.Provider resolveProvider() {
        if (mockAi) return AiModelProperties.Provider.MOCK;
        // The user's own account comes first, also when it is unknown or has no key: calls then fail and say why,
        // they never move to official AI. The one exception is a call explicitly marked official on this thread.
        if (ownAccountSelected()) {
            return com.checkba.service.ai.own.OfficialImagePermits.isOfficialAuthorizedOnThread()
                    ? AiModelProperties.Provider.AWD_CLOUD : AiModelProperties.Provider.OWN_ACCOUNT;
        }
        // Official desktop cloud calls must use the signed-in account, never an old DB/env key.
        if (localMode && !isExplicitLocalProvider()) return AiModelProperties.Provider.AWD_CLOUD;
        String configured = systemSettingService.get("ai.activeProvider", null);
        if (configured != null && !configured.isBlank()) {
            try {
                AiModelProperties.Provider stored = AiModelProperties.Provider.valueOf(configured.trim().toUpperCase());
                // 模拟档只认 ai.mock.enabled、自己的账户只认 ai.own.active，库里存的值不算数
                if (stored.storable()) return stored;
                log.warn("Ignoring ai.activeProvider={}; it cannot be chosen by this setting", stored);
            } catch (IllegalArgumentException e) {
                log.warn("Unknown ai.activeProvider value '{}', falling back to static config", configured);
            }
        }
        return aiModelProperties.getProvider();
    }

    /**
     * 用户是否在设置页里**显式**把供应商选成了本地 OLLAMA。
     *
     * <p>必须与 {@link #resolveProvider()} 区分开：yml 的静态默认值恰好也是 OLLAMA，
     * 而那只是「还没配过」，不代表用户要求内容留在本机——既有契约是
     * 「静态供应商是什么都不妨碍用户从模型选择器里挑云端模型」（见
     * ChatModelFactoryTest.allowedModelAlwaysUsesOpenRouter）。
     * 只有 DB 里真写着 OLLAMA，才是那句明确的「不要把内容发出去」。
     */
    private boolean isExplicitLocalProvider() {
        String configured = systemSettingService.get("ai.activeProvider", null);
        return configured != null
                && AiModelProperties.Provider.OLLAMA.name().equalsIgnoreCase(configured.trim());
    }

    /**
     * 读取系统设置，DB 里的空白值视为未配置、回退默认值。
     * 向导/管理后台保存时未填的字段会以空串写入 DB（toSettingsUpdates 的 safe()），
     * 直接用会把 baseUrl 等必填项置空导致构建模型失败。
     */
    private String getSetting(String key, String fallback) {
        String value = systemSettingService.get(key, null);
        return (value == null || value.isBlank()) ? fallback : value;
    }

    /**
     * 本地 Ollama 的 system_setting 覆盖键（写入方是 admin 页的「本地 Ollama」分区）。
     *
     * <p><b>为什么定义在路由这一侧</b>：真实路由读哪个键，连通性探测就必须读同一个键。
     * 两边各写一份字面量的话，用户在设置页换了本机模型后会出现
     * 「探测说已就绪、对话却发给 yml 里那个模型」——显示与实际不一致，
     * 正是这次改造要消灭的那类问题。{@link OllamaProbeService} 直接引用这两个常量。
     */
    public static final String SETTING_OLLAMA_BASE_URL = "ai.ollama.baseUrl";
    public static final String SETTING_OLLAMA_MODEL = "ai.ollama.modelName";

    /** 本地 Ollama 目标模型：DB 覆盖优先于 yml（空白视为未配置，与 external.openrouter.* 同口径） */
    public String resolveOllamaModelName() {
        return getSetting(SETTING_OLLAMA_MODEL, aiModelProperties.getOllama().getModelName());
    }

    /** 本地 Ollama 服务地址：口径同 {@link #resolveOllamaModelName()} */
    public String resolveOllamaBaseUrl() {
        return getSetting(SETTING_OLLAMA_BASE_URL, aiModelProperties.getOllama().getBaseUrl());
    }

    /**
     * BYOK（OpenRouter 自备 Key）凭据的 system_setting 键与解析入口。
     *
     * <p><b>为什么要收口成一份</b>：这两个键决定「哪把密钥发给哪个地址」。此前 PptxTools
     * 为了给 pptx-service 下发 model_config，自己复制了一份同语义的解析（因为 getSetting 是
     * private），于是同一件事有两处口径——本仓在密钥解析上反复踩过这个坑：改了一处、
     * 另一处继续读旧键，表现是「设置页填了 Key，某个功能仍说没配」。
     * 这里对外只暴露解析结果，不暴露键，调用方也就没机会写第二份。
     */
    public static final String SETTING_OPENROUTER_API_KEY = "external.openrouter.apiKey";
    public static final String SETTING_OPENROUTER_BASE_URL = "external.openrouter.baseUrl";

    /** BYOK 的 OpenRouter API Key：DB 覆盖优先于 yml（空白视为未配置）。**不是平台通道的 key**。 */
    public String resolveOpenRouterApiKey() {
        return getSetting(SETTING_OPENROUTER_API_KEY, aiModelProperties.getOpenRouter().getApiKey());
    }

    /** BYOK 的 OpenRouter 地址：口径同上 */
    public String resolveOpenRouterBaseUrl() {
        return getSetting(SETTING_OPENROUTER_BASE_URL, aiModelProperties.getOpenRouter().getBaseUrl());
    }

    /** A turn's frozen channel cannot migrate to another provider while its decision is queued. */
    public DecisionCredentials decisionCredentials(String selectedModel, AiModelProperties.Provider expectedChannel) {
        if (expectedChannel != AiModelProperties.Provider.AWD_CLOUD
                && expectedChannel != AiModelProperties.Provider.OPENROUTER) return null;
        ResolvedTarget target = resolveTarget(selectedModel, false);
        if (target.channel() != expectedChannel) return null;
        boolean platform = target.channel() == AiModelProperties.Provider.AWD_CLOUD;
        if (platform) {
            PlatformAiKeyService.Resolved connection = platformConnection(target.modelId());
            if (connection.bailian()) return null;
            return new DecisionCredentials(connection.apiKey(), platformBaseUrl(connection), true);
        }
        return new DecisionCredentials(resolveOpenRouterApiKey(), resolveOpenRouterBaseUrl(), false);
    }

    /** Deliberately redacted: credentials must never appear in record-generated toString/logging. */
    public record DecisionCredentials(String apiKey, String baseUrl, boolean platform) {
        @Override public String toString() { return "DecisionCredentials[redacted]"; }
    }

    /**
     * 清空模型实例缓存。管理后台/向导保存 API key、baseUrl 等配置后必须调用，
     * 否则旧配置构建的实例会一直用到进程重启。
     */
    public void clearCache() {
        modelCache.clear();
        streamingModelCache.clear();
        log.info("ChatModel caches cleared (config updated)");
    }

    /**
     * 解析当前生效的默认模型：优先 system_setting 的 ai.defaultModel（设置页/向导写入），
     * 空则回退 yml 的 ai.model.open-router.default-model。
     *
     * <p>本类里所有「非白名单 / 空 modelId」的回落都必须走这里，否则管理员在设置页换了默认模型，
     * 只有前端下拉的默认选项变了、后端回落路径还钉在 yml 上（两份口径的老毛病）。
     */
    public String resolveDefaultModel() {
        if (usesOwnAccount()) return ownAiRouting.modelFor(null);
        String configured = AllowedModels.canonicalModelId(getSetting("ai.defaultModel", aiModelProperties.getOpenRouter().getDefaultModel()));
        return canResolvePlatformCatalog() ? offeredOrDefault(platformModelCatalog.resolve(configured)) : configured;
    }

    /** The default an admin last chose in the settings. On a server, an older stored default does not count, see {@link #mainAnswerModel}. */
    public static final String KEY_DEFAULT_MODEL_CHOSEN = "ai.defaultModel.chosen";

    /**
     * International platform: the model that answers what a person asks when no model is named, or null for the old default.
     * A default the user stored comes first, then {@code platform.intl.main-model} where the region allows it.
     *
     * <p>On a server the stored default is one row for everybody, maybe set long before Opus. It only counts when an admin
     * chose it since (dev-board#2989). Background work never comes here.
     */
    private String mainAnswerModel() {
        if (!canResolvePlatformCatalog()) return null;
        var catalog = platformModelCatalog.current();
        if (platformAiChannel.isBailian() && catalog.mainModel() == null) return null; // the China site
        String stored = getSetting("ai.defaultModel", null);
        if (stored != null && (localMode || stored.equals(getSetting(KEY_DEFAULT_MODEL_CHOSEN, null)))) {
            String id = AllowedModels.canonicalModelId(stored);
            if (!intlProps().isUnserved(id) && !notOffered(id) && regionPolicy().allowsPlatform(id)
                    && catalog.models().stream().anyMatch(m -> m.id().equals(id))) return id;
        }
        var main = platformModelCatalog.mainModel(catalog);
        return main == null ? null : main.id();
    }

    /** What a question without a named model really runs on; the model lists show this one as the default. */
    public String resolveMainModel() {
        String main = mainAnswerModel();
        if (main != null) return main;
        // International site, firm accounts included: an unnamed question runs on the list's own default (adaptPlatformRoute).
        if (canResolvePlatformCatalog() && !platformAiChannel.isBailian()) return platformModelCatalog.current().defaultModel();
        return resolveDefaultModel();
    }

    /**
     * 辅助模型的非流式 ChatLanguageModel：服务起标题、上下文摘要、记忆抽取、memory_search、
     * 文件自动打标签这些「用户看不见但每轮都在跑」的内部调用。
     *
     * <p>模型 ID 取 system_setting 的 ai.auxModel，空则回退 yml 的 ai.aux-model。
     *
     * <p>两个刻意的设计：
     * ① 内部直接复用 {@link #getChatModel(String)}，因此平台通道短路仍在最前面——
     * AWD_CLOUD 下辅助调用照样走平台密钥、计在平台额度里，这才是「用便宜模型省钱」的前提；
     * 自己另建 OpenRouter 客户端会把这些调用悄悄记到用户的 BYOK key 上。
     * ② 非白名单一律拒绝并抛业务异常，不静默回落默认模型：failover 链踩过同一个坑
     * （候选不在白名单 → 被回落成默认模型 → 看着切了实则原地踏步），
     * 辅助模型如果被静默换成贵模型，账单要到月底才看得出来。
     */
    public ChatLanguageModel getAuxChatModel() {
        return getChatModel(validatedAuxModelId());
    }

    /** Titles, conversation summaries, memory notes and the document analysis only; other helpers retain their existing route. */
    public ChatLanguageModel getSmallHelperModel() {
        String modelId = smallHelperModelId();
        // Use the normal platform transport: credentials, credits and the live before-send consent gate stay in force.
        return modelId == null ? getAuxChatModel() : handOut(getOrCreatePlatformModel(modelId), modelId);
    }

    /** The model {@link #getSmallHelperModel()} would send now; display only and never throws, like {@link #auxModelIdInEffect()}. */
    public String smallHelperModelIdInEffect() {
        try {
            String modelId = smallHelperModelId();
            if (modelId != null) return modelId;
        } catch (RuntimeException e) {
            log.warn("Small helper model in effect is unknown: {}", com.checkba.util.LogSafe.why(e));
        }
        return auxModelIdInEffect();
    }

    /** null = this account has no small helper of its own: the existing helper route applies. */
    private String smallHelperModelId() {
        String chosen = systemSettingService.get(AuxModelResolver.SETTING_AUX_MODEL, null);
        if (usesOwnAccount() || !usesProviderCatalog() || !platformAiChannel.isBailian()
                || !platformAiChannel.availableFor(PlatformAiUserScope.current())
                || chosen != null && !chosen.isBlank()) return null;
        // Bailian does not use the OpenRouter zero-retention helper (see underZeroRetention).
        // Freeze the selection once, including helper-only entries that resolve() would replace by the default.
        PlatformModelCatalog.Catalog catalog = platformModelCatalog.current();
        String small = "qwen3.8-flash";
        boolean offered = java.util.stream.Stream.concat(catalog.models().stream(), catalog.helperModels().stream())
                .anyMatch(m -> small.equals(m.id()));
        String modelId = offered ? small : platformModelCatalog.resolveModel(catalog, auxModelResolver.auxModelId(), false).id();
        if (withoutConsent(PlatformAiUserScope.current()) && !catalog.mainlandModels().contains(modelId)) {
            String mainland = platformModelCatalog.mainlandInsteadOf(catalog, modelId, false);
            if (mainland != null) modelId = mainland;
        }
        return modelId;
    }

    /**
     * dev-board#2280：辅助调用替哪个模型干活。先看 {@link HelperModelScope}（编排器、记忆管线、上下文压缩显式绑定的
     * 会话模型），再看工具调用的 {@link com.checkba.service.ai.tools.ToolContextHolder}，都没有（上传打标签、解析、
     * 合同审查等不属于某个会话的调用）就按用户的默认模型。
     */
    public String helperKeyModel() {
        // 智能模式的 "auto" 不是一个模型：跳过它往下找（复审 1）；都找不到具体模型时由 zdrHelperFor 按零留存处理
        String scoped = HelperModelScope.current();
        if (concreteModel(scoped)) return scoped;
        String tool = com.checkba.service.ai.tools.ToolContextHolder.currentModelId();
        if (concreteModel(tool)) return tool;
        return resolveDefaultModel();
    }

    private static boolean concreteModel(String modelId) {
        return modelId != null && !modelId.isBlank() && !SmartModelRouter.AUTO_MODEL_ID.equalsIgnoreCase(modelId.trim());
    }

    /**
     * 替 {@code keyModel} 干活的辅助调用要发到的零留存辅助模型（dev-board#2280）：{@code keyModel} 在 zdr-models 上、
     * 且这一路真的发往 OpenRouter（百炼通道不经 OpenRouter）时返回 {@code ai.provider-routing.zdr-helper-model}，
     * 否则返回 null（照旧用辅助模型）。
     */
    public String zdrHelperFor(String keyModel) {
        // intl: every helper call goes to the intl helper model under the intl provider policy
        if (intlPlatform()) return AllowedModels.canonicalModelId(intlProps().getHelperModel().trim());
        if (!underZeroRetention(keyModel)) return null;
        String helper = providerRoutingProperties.getZdrHelperModel();
        return helper == null || helper.isBlank() ? null : AllowedModels.canonicalModelId(helper.trim());
    }

    private boolean underZeroRetention(String keyModel) {
        if (usesOwnAccount()) return false; // the provider the user chose, under the user's own agreement with it
        com.checkba.config.AiProviderRoutingProperties r = providerRoutingProperties;
        if (r == null || keyModel == null || keyModel.isBlank()) return false;
        // 没解析成具体模型的 "auto"：路由可能选到名单内的模型，宁可按零留存走（fail closed）
        boolean auto = SmartModelRouter.AUTO_MODEL_ID.equalsIgnoreCase(keyModel.trim());
        if (!auto && !isZdrForced(AllowedModels.canonicalModelId(keyModel.trim()))) return false;
        if (auto && (r.getZdrModels() == null || r.getZdrModels().isEmpty())) return false;
        return !(usesProviderCatalog() && platformAiChannel.isBailian());
    }

    /**
     * 发给 {@code modelId} 的请求此刻真的会带 {@code provider.zdr=true}（或根本不出本机）。名单内的模型经
     * 非 OpenRouter 地址或 awdai_ 网关发出时不带，见 {@link #privacyRoutedChatModel}。
     */
    boolean zeroRetentionRouted(String modelId) {
        ResolvedTarget target = resolveTarget(modelId, false);
        return switch (target.channel()) {
            case OLLAMA, MOCK -> true;
            case OWN_ACCOUNT -> false;
            case AWD_CLOUD -> !platformAiChannel.isBailian() && isZdrForced(target.modelId())
                    && acceptsProviderRouting(aiModelProperties.getOpenRouter().getBaseUrl());
            case OPENROUTER -> {
                String key = resolveOpenRouterApiKey();
                yield isZdrForced(target.modelId()) && (key == null || !key.startsWith("awdai_"))
                        && acceptsProviderRouting(resolveOpenRouterBaseUrl());
            }
        };
    }

    /**
     * 「下一句建议」发给哪个模型；null = 不发。{@code turnModel} 是服务端记下的、真正跑完这一轮的模型
     * （{@link AgentRunStateService#turnModel}）。零留存约束下（不知道是哪个模型跑的也算）只用这一轮的模型本身，
     * 且请求要带得上 zdr 过滤，否则不发；不换成零留存辅助模型，浏览器传来的 {@code requestedModel} 也不参与
     * （所有者规则：这一轮的模型用不了就不发建议）。不在约束下（名单外的一轮、百炼通道）照旧用 requestedModel。
     */
    public String suggestionModelId(String requestedModel, String turnModel) {
        String key = concreteModel(turnModel) ? turnModel : SmartModelRouter.AUTO_MODEL_ID;
        if (!underZeroRetention(key)) return requestedModel;
        return concreteModel(turnModel) && zeroRetentionRouted(turnModel) ? turnModel : null;
    }

    /**
     * 调用方点名了模型（插件 LLM 的 modelId、子 Agent 的指定模型）时的同一条规则（dev-board#2280 复审 2）：
     * {@code keyModel} 不在零留存约束下 → 照用点名的模型；在约束下 → 点名的模型本身在 zdr-models 上才照用，
     * 否则改走零留存辅助模型。
     */
    public String namedHelperModelId(String namedModel, String keyModel) {
        // dev-board#2863: background work that names an official model runs on the user's own small model
        if (usesOwnAccount()) return ownAiRouting.auxModel();
        String zdr = zdrHelperFor(keyModel);
        if (zdr == null) return namedModel;
        return isZdrForced(AllowedModels.canonicalModelId(namedModel.trim())) ? namedModel : zdr;
    }

    /** 替 {@code keyModel} 干活的文字辅助调用用哪个模型：零留存会话 → 零留存辅助模型，否则辅助模型。 */
    public String helperModelId(String keyModel) {
        if (usesOwnAccount()) return ownAiRouting.auxModel();
        String zdr = zdrHelperFor(keyModel);
        return zdr != null ? zdr : auxModelResolver.auxModelId();
    }

    /**
     * {@link #getAuxChatModel()} 这一刻会发出去的模型 ID（dev-board#2837）：与发送走同一条路（平台目录换过的、
     * 本地 Ollama 的都算），<b>只用于还没建模型时的预估与展示</b>。平台目录按身份读，要在发送用的同一个
     * {@link PlatformAiUserScope} 里调。不抛错：目录读不到时给配置的名字。
     *
     * <p>记账不要用它：它会再读一次目录，调用期间目录默认变了就记错模型。记账用 {@link #modelIdOf}。
     */
    public String auxModelIdInEffect() {
        String key = null;
        try {
            key = helperKeyModel();
            return resolveEffectiveModelId(validatedHelperModelId(key));
        } catch (RuntimeException e) {
            log.warn("Helper model in effect is unknown, using the configured one: {}", com.checkba.util.LogSafe.why(e));
            return helperModelId(key);
        }
    }

    /** 交出去的每个模型对象发的是哪个模型 id。弱引用；模型包装类都没有重写 equals，等于按对象身份。 */
    private final Map<ChatLanguageModel, String> handedOut =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());

    private ChatLanguageModel handOut(ChatLanguageModel model, String modelId) {
        handedOut.put(model, modelId);
        return model;
    }

    /**
     * 本工厂交出的这个模型对象发出去的模型 ID（dev-board#2837）：建模型时就定下，不再读目录，也不需要身份作用域。
     * 调用之后记账一律用它。不是本工厂交出的对象给配置的辅助模型名，同样不读目录。
     */
    public String modelIdOf(ChatLanguageModel model) {
        String id = handedOut.get(model);
        if (id != null) return id;
        log.warn("Model id of an unknown model object requested, using the configured helper model");
        return auxModelResolver.auxModelId();
    }

    /**
     * 看图的辅助调用（dev-board#2280 Q3）：零留存辅助模型不能看图。会话模型不在 zdr-models 上 → 辅助模型（照旧）；
     * 在名单上 → 该会话模型自己（它本身零留存）能看图就用它，不能看图返回 null，调用方拒绝视觉这一步并提示。
     * 不属于某个会话的看图调用见 {@link #standaloneVisionModelId()}。
     */
    public String visionHelperModelId(String keyModel) {
        if (usesOwnAccount()) {
            String aux = ownAiRouting.auxModel();
            if (effectiveModelSupportsVision(aux)) return aux;
            String main = ownAiRouting.modelFor(concreteModel(keyModel) ? keyModel : null);
            return effectiveModelSupportsVision(main) ? main : null;
        }
        if (zdrHelperFor(keyModel) == null) return validatedHelperModelId(keyModel);
        if (!concreteModel(keyModel)) return null;
        String main = AllowedModels.canonicalModelId(keyModel.trim());
        return effectiveModelSupportsVision(main) ? main : null;
    }

    /** 不属于某个会话的辅助调用这一刻是否在零留存约束下（按用户默认模型判）。 */
    public boolean zeroRetentionHelpersActive() {
        return zdrHelperFor(helperKeyModel()) != null;
    }

    /**
     * 不属于某个会话的看图调用（版面检查）用哪个模型：与 {@link #visionHelperModelId} 同一规则，按用户默认模型判。
     * null = 拿不到能看图的零留存通道，调用方拒绝并提示 {@link #standaloneVisionRefusalNotice()}。
     */
    public String standaloneVisionModelId() {
        String model = visionHelperModelId(helperKeyModel());
        return model != null && zeroRetentionHelpersActive() && !zeroRetentionRouted(model) ? null : model;
    }

    private String validatedAuxModelId() {
        return validatedHelperModelId(helperKeyModel());
    }

    private String validatedHelperModelId(String keyModel) {
        String auxModel = helperModelId(keyModel);
        if (usesOwnAccount()) return auxModel;
        if (usesProviderCatalog()) return platformModelCatalog.resolve(auxModel);
        if (!AllowedModels.isAllowed(auxModel)) {
            throw new com.checkba.exception.FeatureNotConfiguredException("ai-aux-model",
                    "辅助模型「" + auxModel + "」不在可用模型清单内，"
                            + "到设置页的 AI 供应商里重新选一个辅助模型即可");
        }
        return auxModel;
    }

    /** Request-scoped deadline for explicit inline review; never cache or automatically retry it. */
    public ChatLanguageModel getAuxChatModel(java.time.Duration timeout) {
        return getChatModel(validatedAuxModelId(), timeout);
    }

    /** Bounded optional request through the user's selected provider, without fallback/retries. */
    public ChatLanguageModel getChatModel(String modelId, java.time.Duration timeout) {
        return getChatModel(modelId, timeout, null);
    }

    public ChatLanguageModel getChatModel(String modelId, java.time.Duration timeout, Integer maxOutputTokens) {
        if (timeout == null || timeout.isZero() || timeout.isNegative()) {
            throw new IllegalArgumentException("Auxiliary request deadline expired");
        }
        long started = System.nanoTime();
        ResolvedTarget target = resolveTarget(modelId, true);
        recordModelUse(target.channel().name(), target.modelId(), false);
        if (target.channel() == AiModelProperties.Provider.MOCK) return handOut(MockChatModel.INSTANCE, target.modelId());
        if (target.channel() == AiModelProperties.Provider.OWN_ACCOUNT) {
            return handOut(DsmlSafeChatModel.of(ownAiRouting.blocking(target.modelId(), remainingTimeout(timeout, started),
                    maxOutputTokens), target.modelId()), target.modelId());
        }
        if (target.channel() == AiModelProperties.Provider.OLLAMA) {
            return handOut(DsmlSafeChatModel.of(OllamaChatModel.builder().baseUrl(resolveOllamaBaseUrl()).modelName(target.modelId())
                    .temperature(aiModelProperties.getOllama().getTemperature()).numPredict(maxOutputTokens)
                    .timeout(remainingTimeout(timeout, started)).maxRetries(0).build(), target.modelId()), target.modelId());
        }
        boolean platform = target.channel() == AiModelProperties.Provider.AWD_CLOUD;
        PlatformAiKeyService.Resolved connection = platform ? platformConnection(target.modelId()) : null;
        String key = platform ? connection.apiKey() : resolveOpenRouterApiKey();
        String baseUrl = platform ? platformBaseUrl(connection) : resolveOpenRouterBaseUrl();
        ChatLanguageModel routed = privacyRoutedChatModel(key, baseUrl, target.modelId(), remainingTimeout(timeout, started),
                maxOutputTokens, platform && connection.bailian(), platform);
        if (routed != null) return handOut(routed, target.modelId());
        boolean gateway = (platform && connection.bailian()) || isWebsiteGatewayKey(key);
        ChatLanguageModel blocking = blockingChatModel(key, baseUrl, target.modelId(), remainingTimeout(timeout, started),
                maxOutputTokens, platform ? platformHeaders(key, target.modelId()) : java.util.Map.of(),
                platform ? turnListeners(key) : java.util.List.of(), gateway);
        return handOut(DsmlSafeChatModel.gated(DsmlSafeChatModel.of(blocking, target.modelId()), platform ? sendGate(target.modelId()) : null), target.modelId());
    }

    /** Explicit account-billed server work must never inherit the server's BYOK/local default. */
    public PlatformChatModel getPlatformChatModel(java.time.Duration timeout, Integer maxOutputTokens) {
        return official(() -> platformChatModel(timeout, maxOutputTokens, null));
    }

    /** Output tokens Claude may think with on top of the answer itself: it always thinks, and thinking counts as output. */
    static final int ANSWER_THINKING_TOKENS = 4096;

    /**
     * Account-billed server work whose text a person asked for and reads (chat-app replies, client assistant, mobile assistant):
     * the main answer model where this person may use it, otherwise exactly {@link #getPlatformChatModel} (dev-board#2990).
     * When the main model fails or answers nothing, the old default answers once in the time that is left;
     * {@link PlatformChatModel#modelId()} names the one that really answered.
     *
     * @param unanswered told the model and its tokens when the main model used some but answered nothing, before the second one is asked
     */
    public PlatformChatModel getPlatformAnswerModel(java.time.Duration timeout, int maxOutputTokens,
                                                    java.util.function.BiConsumer<String, dev.langchain4j.model.output.TokenUsage> unanswered) {
        return official(() -> {
            long started = System.nanoTime();
            requirePlatformAccount(timeout);
            String main = mainAnswerModel();
            if (main == null || !AiRegionPolicy.isClosedWeight(main)) return platformChatModel(remainingTimeout(timeout, started), maxOutputTokens, null);
            PlatformChatModel first = platformChatModel(remainingTimeout(timeout, started), maxOutputTokens + ANSWER_THINKING_TOKENS, main);
            // Website gateway calls may already have been accepted before a disconnect or timeout; do not send a second paid model (dev-board#3172).
            if (first.websiteGateway() || usesWebsiteGateway()) return first;
            Long userId = PlatformAiUserScope.current();
            boolean exempt = ConsentExemption.active();
            // Looked up once: what a caller counted on before asking is what is asked (dev-board#3010).
            var second = org.springframework.util.function.SingletonSupplier.of(this::openWeightDefault);
            var model = new AnswerWithFallback(first, () -> {
                java.util.function.Supplier<PlatformChatModel> usual = () -> official(() -> {
                    String other = second.obtain(); // first: looking it up takes time too
                    if (AiRegionPolicy.isClosedWeight(other)) return null;
                    return platformChatModel(remainingTimeout(timeout, started), maxOutputTokens, other);
                });
                return PlatformAiUserScope.call(userId, () -> exempt ? ConsentExemption.call(usual) : usual.get());
            }, () -> timeout.minusNanos(System.nanoTime() - started), unanswered, second::obtain);
            return new PlatformChatModel(model, model::answeredBy);
        });
    }

    /** The default of this server, or the built-in one when an administrator chose the closed-weight model that just failed. */
    private String openWeightDefault() {
        String usual = resolvePlatformModel("default", true);
        return AiRegionPolicy.isClosedWeight(usual) ? intlDefaultModel() : usual;
    }

    /** The model that answers when {@code first} cannot, null when no second one is asked. For the estimate made before asking (dev-board#3010). */
    public String secondAnswerModel(PlatformChatModel first) {
        if (!(first.model() instanceof AnswerWithFallback a)) return null;
        String second = official(a::second);
        return AiRegionPolicy.isClosedWeight(second) ? null : second;
    }

    /** {@code told} hears the second model's name right before it is asked, and stops that by throwing. */
    public static void beforeSecond(PlatformChatModel asked, java.util.function.Consumer<String> told) {
        if (asked.model() instanceof AnswerWithFallback a) a.beforeSecond(told);
    }

    /** Why the main model failed although a second one was then asked, null when it did not fail. */
    public static RuntimeException firstFailure(PlatformChatModel asked) {
        return asked.model() instanceof AnswerWithFallback a ? a.firstFailure() : null;
    }

    /** Most tokens an answer asked for with {@code maxOutputTokens} may come to; the China gateway lets a thinking model use twice as many. */
    public int mostAnswerTokens(String model, int maxOutputTokens) {
        int most = AiRegionPolicy.isClosedWeight(model) ? maxOutputTokens + ANSWER_THINKING_TOKENS : maxOutputTokens;
        return platformAiChannel.isBailian() ? 2 * most : most;
    }

    private void requirePlatformAccount(java.time.Duration timeout) {
        if (timeout == null || timeout.isZero() || timeout.isNegative()) {
            throw new IllegalArgumentException("Platform request deadline expired");
        }
        Long userId = PlatformAiUserScope.current();
        if (userId == null || (!localMode && platformAiChannel.usesMachineKey(userId))) {
            throw new com.checkba.service.account.AccountException(
                    com.checkba.service.account.AccountException.Kind.CONFLICT,
                    com.checkba.service.LangText.branded(
                            "本次沟通助手未连接可用的平台账户，请连接 [[brand]] 账户后重试",
                            "No usable platform account is linked to this assistant session. Connect your [[brand]] account and try again."));
        }
    }

    /** @param chosen the model to use, null for the default of this server */
    private PlatformChatModel platformChatModel(java.time.Duration timeout, Integer maxOutputTokens, String chosen) {
        requirePlatformAccount(timeout);
        long started = System.nanoTime();
        String modelId = chosen != null ? chosen : resolvePlatformModel("default", true);
        PlatformAiKeyService.Resolved connection = platformConnection(modelId); // Per-user credits, identity and usage baseline; failure is terminal.
        ChatLanguageModel routed = privacyRoutedChatModel(connection.apiKey(), platformBaseUrl(connection), modelId,
                remainingTimeout(timeout, started), maxOutputTokens, connection.bailian(), true);
        if (routed != null) {
            recordModelUse(AiModelProperties.Provider.AWD_CLOUD.name(), modelId, false);
            return new PlatformChatModel(routed, modelId);
        }
        ChatLanguageModel model = blockingChatModel(connection.apiKey(), platformBaseUrl(connection), modelId,
                remainingTimeout(timeout, started), maxOutputTokens, platformHeaders(connection.apiKey(), modelId),
                turnListeners(connection.apiKey()), connection.bailian() || isWebsiteGatewayKey(connection.apiKey()));
        recordModelUse(AiModelProperties.Provider.AWD_CLOUD.name(), modelId, false);
        return new PlatformChatModel(DsmlSafeChatModel.gated(DsmlSafeChatModel.of(model, modelId), sendGate(modelId)), modelId);
    }

    /** Feature key of the capture refusal above, so the capture row can keep the reason and show its notice (dev-board#2377). */
    public static final String CAPTURE_ZERO_RETENTION_VISION = "capture-zero-retention-vision";

    /** Optional capture organization: exact auxiliary model, account credits, no provider/model fallback. */
    public PlatformChatModel getPlatformAuxChatModel(java.time.Duration timeout, Integer maxOutputTokens,
                                                    boolean requiresVision) {
        return official(() -> platformAuxChatModel(timeout, maxOutputTokens, requiresVision));
    }

    private PlatformChatModel platformAuxChatModel(java.time.Duration timeout, Integer maxOutputTokens,
                                                   boolean requiresVision) {
        if (timeout == null || timeout.isZero() || timeout.isNegative())
            throw new IllegalArgumentException("Platform auxiliary request deadline expired");
        long started = System.nanoTime();
        Long userId = PlatformAiUserScope.current();
        if (userId == null || (!localMode && platformAiChannel.usesMachineKey(userId)))
            throw new com.checkba.service.account.AccountException(
                    com.checkba.service.account.AccountException.Kind.CONFLICT,
                    com.checkba.service.LangText.of("请连接账户后使用采集整理", "Connect your account to organize captures"));
        boolean bailian = platformAiChannel.isBailian();
        // intl: open-weight helper under the intl provider policy; photos/video need a vision model, so they use the
        // intl higher-tier model (Kimi K3, zero-retention hosts outside mainland China) instead of being refused
        String intlHelper = bailian ? null : AllowedModels.canonicalModelId(
                (requiresVision ? intlProps().getDeepModel() : intlProps().getHelperModel()).trim());
        String modelId = intlHelper != null ? intlHelper : captureHelperModel(bailian);
        if (bailian) modelId = withConsent(modelId);
        PlatformAiKeyService.Resolved connection = platformConnection(modelId);
        PlatformModelCatalog.Model catalogModel = platformModelCatalog == null ? null : platformModelCatalog.model(modelId);
        if (catalogModel == null && bailian && platformModelCatalog != null) catalogModel = platformModelCatalog.helper(modelId);
        boolean available = platformModelCatalog != null ? catalogModel != null
                : !connection.bailian() && AllowedModels.isAllowed(modelId);
        boolean vision = catalogModel != null ? catalogModel.supportsVision() : AllowedModels.supportsVision(modelId);
        if (!available || requiresVision && !vision)
            throw new com.checkba.exception.FeatureNotConfiguredException("ai-aux-model",
                    com.checkba.service.LangText.of("当前辅助模型不可用或不支持所需输入", "The auxiliary model is unavailable or does not support this input"));
        ChatLanguageModel routed = privacyRoutedChatModel(connection.apiKey(), platformBaseUrl(connection), modelId,
                remainingTimeout(timeout, started), maxOutputTokens, connection.bailian(), true);
        if (routed != null) {
            recordModelUse(AiModelProperties.Provider.AWD_CLOUD.name(), modelId, false);
            return new PlatformChatModel(routed, modelId);
        }
        ChatLanguageModel model = blockingChatModel(connection.apiKey(), platformBaseUrl(connection), modelId,
                remainingTimeout(timeout, started), maxOutputTokens, platformHeaders(connection.apiKey(), modelId),
                turnListeners(connection.apiKey()), connection.bailian() || isWebsiteGatewayKey(connection.apiKey()));
        recordModelUse(AiModelProperties.Provider.AWD_CLOUD.name(), modelId, false);
        return new PlatformChatModel(DsmlSafeChatModel.gated(DsmlSafeChatModel.of(model, modelId), sendGate(modelId)), modelId);
    }

    private ChatLanguageModel blockingChatModel(String apiKey, String baseUrl, String modelId,
                                                java.time.Duration timeout, Integer maxOutputTokens,
                                                java.util.Map<String, String> headers,
                                                java.util.List<dev.langchain4j.model.chat.listener.ChatModelListener> listeners,
                                                boolean websiteGateway) {
        if (websiteGateway) {
            return new GatewayBlockingChatModel(apiKey, baseUrl, modelId, timeout, maxOutputTokens, headers);
        }
        return OpenAiChatModel.builder().apiKey(apiKey)
                .baseUrl(baseUrl).modelName(modelId)
                .customHeaders(headers).listeners(listeners)
                .timeout(timeout).maxRetries(0).maxTokens(maxOutputTokens)
                .logRequests(false).logResponses(false).build();
    }

    private String captureHelperModel(boolean bailian) {
        String modelId = AllowedModels.canonicalModelId(auxModelResolver.auxModelId()).trim();
        // Migrate only the former low-cost default; never let catalogue.resolve upgrade to a main model.
        return bailian && AllowedModels.QWEN_3_7_FLASH.getModelId().equals(modelId) ? "qwen3.8-flash" : modelId;
    }

    /** @param answeredBy the model that answered; before {@code generate} the one that will be asked first */
    public record PlatformChatModel(ChatLanguageModel model, java.util.function.Supplier<String> answeredBy) {
        public PlatformChatModel(ChatLanguageModel model, String modelId) { this(model, () -> modelId); }
        public String modelId() { return answeredBy.get(); }
        public boolean websiteGateway() { return isWebsiteGateway(model); }
    }

    /** 不属于会话的看图调用被拒时给用户的话：这类调用跟随设置里的默认模型，所以让用户去换它（20 语种）。 */
    public static String zeroRetentionDefaultNoVisionNotice() {
        return com.checkba.service.LangText.of(ZERO_RETENTION_DEFAULT_NO_VISION);
    }

    static final java.util.Map<String, String> ZERO_RETENTION_DEFAULT_NO_VISION = java.util.Map.ofEntries(
            java.util.Map.entry("zh-CN", "当前默认模型不能读取图片，版面检查未运行，也没有发送任何内容。请在设置中把「默认模型」换成能读图的模型后重试。"),
            java.util.Map.entry("zh-TW", "目前的預設模型無法讀取圖片，版面檢查未執行，也沒有傳送任何內容。請在設定中把「預設模型」換成能讀圖的模型後再試一次。"),
            java.util.Map.entry("en-US", "The current default model cannot read images, so the layout check did not run and nothing was sent. In Settings, choose a Default Model that can read images, then try again."),
            java.util.Map.entry("ja-JP", "現在のデフォルトモデルは画像を読み取れないため、レイアウトチェックは実行されず、何も送信されていません。設定で画像を読み取れる「デフォルトモデル」を選んでから、もう一度お試しください。"),
            java.util.Map.entry("ko-KR", "현재 기본 모델은 이미지를 읽을 수 없어 레이아웃 검사를 실행하지 않았으며, 아무 내용도 전송하지 않았습니다. 설정에서 이미지를 읽을 수 있는 ‘기본 모델’을 선택한 후 다시 시도하세요."),
            java.util.Map.entry("th-TH", "โมเดลเริ่มต้นปัจจุบันอ่านรูปภาพไม่ได้ จึงไม่ได้ตรวจเลย์เอาต์และไม่มีการส่งข้อมูลใด ๆ โปรดเลือก “โมเดลเริ่มต้น” ที่อ่านรูปภาพได้ในการตั้งค่า แล้วลองอีกครั้ง"),
            java.util.Map.entry("ms-MY", "Model lalai semasa tidak dapat membaca imej, jadi semakan susun atur tidak dijalankan dan tiada apa-apa dihantar. Dalam Tetapan, pilih “Model Lalai” yang boleh membaca imej, kemudian cuba lagi."),
            java.util.Map.entry("id-ID", "Model default saat ini tidak dapat membaca gambar, sehingga pemeriksaan tata letak tidak dijalankan dan tidak ada yang dikirim. Di Pengaturan, pilih “Model Default” yang dapat membaca gambar, lalu coba lagi."),
            java.util.Map.entry("vi-VN", "Mô hình mặc định hiện tại không đọc được hình ảnh, nên chưa kiểm tra bố cục và không có nội dung nào được gửi đi. Trong Cài đặt, hãy chọn “Mô hình mặc định” đọc được hình ảnh rồi thử lại."),
            java.util.Map.entry("fr-FR", "Le modèle par défaut actuel ne peut pas lire les images ; la vérification de la mise en page n’a donc pas été effectuée et rien n’a été envoyé. Dans les paramètres, choisissez un « Modèle par défaut » capable de lire les images, puis réessayez."),
            java.util.Map.entry("de-DE", "Das aktuelle Standardmodell kann keine Bilder lesen. Die Layoutprüfung wurde daher nicht ausgeführt und nichts wurde gesendet. Wählen Sie in den Einstellungen ein „Standardmodell“, das Bilder lesen kann, und versuchen Sie es erneut."),
            java.util.Map.entry("es-ES", "El modelo predeterminado actual no puede leer imágenes, por lo que la comprobación del diseño no se ha realizado y no se ha enviado nada. En Configuración, elija un «Modelo predeterminado» que pueda leer imágenes y vuelva a intentarlo."),
            java.util.Map.entry("pt-BR", "O modelo padrão atual não consegue ler imagens; por isso, a verificação de layout não foi executada e nada foi enviado. Nas Configurações, escolha um “Modelo Padrão” capaz de ler imagens e tente novamente."),
            java.util.Map.entry("it-IT", "Il modello predefinito attuale non può leggere le immagini, quindi il controllo del layout non è stato eseguito e non è stato inviato nulla. Nelle impostazioni, scegli un “Modello predefinito” in grado di leggere le immagini, poi riprova."),
            java.util.Map.entry("ru-RU", "Текущая модель по умолчанию не умеет читать изображения, поэтому проверка макета не выполнена и ничего не отправлено. В настройках выберите в поле «Модель по умолчанию» модель, которая умеет читать изображения, и повторите попытку."),
            java.util.Map.entry("el-GR", "Το τρέχον προεπιλεγμένο μοντέλο δεν μπορεί να διαβάσει εικόνες, οπότε ο έλεγχος διάταξης δεν εκτελέστηκε και δεν στάλθηκε τίποτα. Στις Ρυθμίσεις, επιλέξτε ως «Προεπιλεγμένο Μοντέλο» ένα που διαβάζει εικόνες και δοκιμάστε ξανά."),
            java.util.Map.entry("tr-TR", "Geçerli varsayılan model görsel okuyamadığı için düzen denetimi yapılmadı ve hiçbir şey gönderilmedi. Ayarlar’da görsel okuyabilen bir “Varsayılan model” seçip yeniden deneyin."),
            java.util.Map.entry("nl-NL", "Het huidige standaardmodel kan geen afbeeldingen lezen. De opmaakcontrole is daarom niet uitgevoerd en er is niets verzonden. Kies in Instellingen een ‘Standaardmodel’ dat afbeeldingen kan lezen en probeer het opnieuw."),
            java.util.Map.entry("hi-IN", "मौजूदा डिफ़ॉल्ट मॉडल इमेज नहीं पढ़ सकता, इसलिए लेआउट जाँच नहीं चली और कुछ भी नहीं भेजा गया। सेटिंग्स में इमेज पढ़ सकने वाला “डिफ़ॉल्ट मॉडल” चुनें और फिर से कोशिश करें।"),
            java.util.Map.entry("ar-SA", "النموذج الافتراضي الحالي لا يستطيع قراءة الصور، لذلك لم يُجرَ فحص التخطيط ولم يُرسَل أي شيء. اختر في الإعدادات «نموذجًا افتراضيًا» يستطيع قراءة الصور، ثم أعد المحاولة."));

    /** 零留存会话里看图的辅助步骤被拒时给用户的话（dev-board#2280 Q3）。 */
    public static String zeroRetentionNoVisionNotice() {
        return com.checkba.service.LangText.of(NO_VISION);
    }

    /** 中性措辞（dev-board#2377）：只说哪一步没做、图片没发出、用户能怎么办，不提任何留存承诺。 */
    static final java.util.Map<String, String> NO_VISION = java.util.Map.ofEntries(
            java.util.Map.entry("zh-CN", "当前模型不能读取图片，这一步视觉检查未运行，图片也没有发送。可改用能读图的模型后重试。"),
            java.util.Map.entry("zh-TW", "目前的模型無法讀取圖片，這一步視覺檢查未執行，圖片也沒有傳送。可改用能讀圖的模型後再試一次。"),
            java.util.Map.entry("en-US", "The current model cannot read images, so this visual check did not run and the images were not sent. Switch to a model that can read images, then try again."),
            java.util.Map.entry("ja-JP", "現在のモデルは画像を読み取れないため、この視覚チェックは実行されず、画像も送信されていません。画像を読み取れるモデルに切り替えてから、もう一度お試しください。"),
            java.util.Map.entry("ko-KR", "현재 모델은 이미지를 읽을 수 없어 이 시각 검사를 실행하지 않았으며, 이미지도 전송하지 않았습니다. 이미지를 읽을 수 있는 모델로 바꾼 후 다시 시도하세요."),
            java.util.Map.entry("th-TH", "โมเดลปัจจุบันอ่านรูปภาพไม่ได้ จึงไม่ได้ตรวจสอบด้วยภาพในขั้นนี้และไม่ได้ส่งรูปภาพออกไป โปรดเปลี่ยนเป็นโมเดลที่อ่านรูปภาพได้ แล้วลองอีกครั้ง"),
            java.util.Map.entry("ms-MY", "Model semasa tidak dapat membaca imej, jadi semakan visual ini tidak dijalankan dan imej tidak dihantar. Tukar kepada model yang boleh membaca imej, kemudian cuba lagi."),
            java.util.Map.entry("id-ID", "Model saat ini tidak dapat membaca gambar, sehingga pemeriksaan visual ini tidak dijalankan dan gambar tidak dikirim. Beralihlah ke model yang dapat membaca gambar, lalu coba lagi."),
            java.util.Map.entry("vi-VN", "Mô hình hiện tại không đọc được hình ảnh, nên bước kiểm tra hình ảnh này chưa chạy và hình ảnh không được gửi đi. Hãy chuyển sang mô hình đọc được hình ảnh rồi thử lại."),
            java.util.Map.entry("fr-FR", "Le modèle actuel ne peut pas lire les images ; cette vérification visuelle n’a donc pas été effectuée et les images n’ont pas été envoyées. Passez à un modèle capable de lire les images, puis réessayez."),
            java.util.Map.entry("de-DE", "Das aktuelle Modell kann keine Bilder lesen. Diese visuelle Prüfung wurde daher nicht ausgeführt und die Bilder wurden nicht gesendet. Wechseln Sie zu einem Modell, das Bilder lesen kann, und versuchen Sie es erneut."),
            java.util.Map.entry("es-ES", "El modelo actual no puede leer imágenes, por lo que esta comprobación visual no se ha realizado y las imágenes no se han enviado. Cambie a un modelo que pueda leer imágenes y vuelva a intentarlo."),
            java.util.Map.entry("pt-BR", "O modelo atual não consegue ler imagens; por isso, esta verificação visual não foi executada e as imagens não foram enviadas. Mude para um modelo capaz de ler imagens e tente novamente."),
            java.util.Map.entry("it-IT", "Il modello attuale non può leggere le immagini, quindi questo controllo visivo non è stato eseguito e le immagini non sono state inviate. Passa a un modello in grado di leggere le immagini, poi riprova."),
            java.util.Map.entry("ru-RU", "Текущая модель не умеет читать изображения, поэтому визуальная проверка не выполнена и изображения не отправлены. Переключитесь на модель, которая умеет читать изображения, и повторите попытку."),
            java.util.Map.entry("el-GR", "Το τρέχον μοντέλο δεν μπορεί να διαβάσει εικόνες, οπότε αυτός ο οπτικός έλεγχος δεν εκτελέστηκε και οι εικόνες δεν στάλθηκαν. Επιλέξτε ένα μοντέλο που διαβάζει εικόνες και δοκιμάστε ξανά."),
            java.util.Map.entry("tr-TR", "Geçerli model görsel okuyamadığı için bu görsel denetim yapılmadı ve görseller gönderilmedi. Görsel okuyabilen bir modele geçip yeniden deneyin."),
            java.util.Map.entry("nl-NL", "Het huidige model kan geen afbeeldingen lezen. Deze visuele controle is daarom niet uitgevoerd en de afbeeldingen zijn niet verzonden. Schakel over naar een model dat afbeeldingen kan lezen en probeer het opnieuw."),
            java.util.Map.entry("hi-IN", "मौजूदा मॉडल इमेज नहीं पढ़ सकता, इसलिए यह दृश्य जाँच नहीं चली और इमेज नहीं भेजी गईं। इमेज पढ़ सकने वाले मॉडल पर स्विच करें और फिर से कोशिश करें।"),
            java.util.Map.entry("ar-SA", "النموذج الحالي لا يستطيع قراءة الصور، لذلك لم يُجرَ هذا الفحص المرئي ولم تُرسَل الصور. انتقل إلى نموذج يستطيع قراءة الصور، ثم أعد المحاولة."));

    /**
     * 版面检查被拒时给用户的话：默认模型本身能看图、只是当前连接带不上所需的过滤（如自定义 API 地址）时说连接的事，
     * 否则说默认模型不能读图（dev-board#2377）。
     */
    public String standaloneVisionRefusalNotice() {
        return visionHelperModelId(helperKeyModel()) != null
                ? com.checkba.service.LangText.of(ROUTE_NO_FILTER) : zeroRetentionDefaultNoVisionNotice();
    }

    /**
     * 采集整理在零留存下看图时的拒绝（dev-board#2377 复审 F2）：这条路不管默认模型能不能看图都拒绝，
     * 所以不能说「换个能看图的模型」；只说在设置里当前选的「默认模型」下这一步不运行、图片没发出、原件保留
     * （复审：没有叫「隐私设置」的控件，点名真实存在的「默认模型」）。
     */
    public static String captureNoVisionNotice() {
        return com.checkba.service.LangText.of(CAPTURE_NO_VISION);
    }

    static final java.util.Map<String, String> CAPTURE_NO_VISION = java.util.Map.ofEntries(
            java.util.Map.entry("zh-CN", "设置中当前选择的「默认模型」下，照片和视频整理这一步不会运行，没有发送任何图片。原文件已保留。"),
            java.util.Map.entry("zh-TW", "在設定中目前選擇的「預設模型」下，照片和影片整理這一步不會執行，沒有傳送任何圖片。原始檔案已保留。"),
            java.util.Map.entry("en-US", "With the Default Model currently chosen in Settings, photo and video sorting does not run, and no images were sent. The original file is kept."),
            java.util.Map.entry("ja-JP", "設定で現在選択されている「デフォルトモデル」では、写真と動画の整理は実行されず、画像は送信されていません。元のファイルはそのまま残っています。"),
            java.util.Map.entry("ko-KR", "설정에서 현재 선택한 ‘기본 모델’에서는 사진 및 동영상 정리가 실행되지 않으며, 이미지를 전송하지 않았습니다. 원본 파일은 그대로 남아 있습니다."),
            java.util.Map.entry("th-TH", "เมื่อใช้ “โมเดลเริ่มต้น” ที่เลือกไว้ในการตั้งค่าขณะนี้ การจัดระเบียบรูปภาพและวิดีโอจะไม่ทำงาน และไม่ได้ส่งรูปภาพใด ๆ ออกไป ไฟล์ต้นฉบับยังคงอยู่"),
            java.util.Map.entry("ms-MY", "Dengan “Model Lalai” yang dipilih dalam Tetapan sekarang, penyusunan foto dan video tidak dijalankan dan tiada imej dihantar. Fail asal masih ada."),
            java.util.Map.entry("id-ID", "Dengan “Model Default” yang dipilih di Pengaturan saat ini, pengaturan foto dan video tidak dijalankan dan tidak ada gambar yang dikirim. File asli tetap ada."),
            java.util.Map.entry("vi-VN", "Với “Mô hình mặc định” đang chọn trong Cài đặt, bước sắp xếp ảnh và video không chạy và không có hình ảnh nào được gửi đi. Tệp gốc vẫn được giữ nguyên."),
            java.util.Map.entry("fr-FR", "Avec le « Modèle par défaut » actuellement choisi dans les paramètres, le classement des photos et vidéos ne s’exécute pas et aucune image n’a été envoyée. Le fichier d’origine est conservé."),
            java.util.Map.entry("de-DE", "Mit dem derzeit in den Einstellungen gewählten „Standardmodell“ wird das Sortieren von Fotos und Videos nicht ausgeführt, und es wurden keine Bilder gesendet. Die Originaldatei bleibt erhalten."),
            java.util.Map.entry("es-ES", "Con el «Modelo predeterminado» elegido ahora en Configuración, la organización de fotos y vídeos no se ejecuta y no se ha enviado ninguna imagen. El archivo original se mantiene."),
            java.util.Map.entry("pt-BR", "Com o “Modelo Padrão” escolhido atualmente nas Configurações, a organização de fotos e vídeos não é executada e nenhuma imagem foi enviada. O arquivo original foi mantido."),
            java.util.Map.entry("it-IT", "Con il “Modello predefinito” attualmente scelto nelle impostazioni, l’ordinamento di foto e video non viene eseguito e non è stata inviata alcuna immagine. Il file originale resta invariato."),
            java.util.Map.entry("ru-RU", "С «Моделью по умолчанию», выбранной сейчас в настройках, сортировка фото и видео не выполняется, и изображения не отправлялись. Исходный файл остаётся без изменений."),
            java.util.Map.entry("el-GR", "Με το «Προεπιλεγμένο Μοντέλο» που έχει επιλεγεί τώρα στις Ρυθμίσεις, η ταξινόμηση φωτογραφιών και βίντεο δεν εκτελείται και δεν στάλθηκαν εικόνες. Το αρχικό αρχείο παραμένει."),
            java.util.Map.entry("tr-TR", "Ayarlar’da şu anda seçili “Varsayılan model” ile fotoğraf ve video düzenleme çalışmaz ve hiçbir görsel gönderilmedi. Özgün dosya olduğu gibi duruyor."),
            java.util.Map.entry("nl-NL", "Met het ‘Standaardmodel’ dat nu in Instellingen is gekozen, wordt het sorteren van foto's en video's niet uitgevoerd en zijn er geen afbeeldingen verzonden. Het originele bestand blijft staan."),
            java.util.Map.entry("hi-IN", "सेटिंग्स में अभी चुने गए “डिफ़ॉल्ट मॉडल” के साथ फ़ोटो और वीडियो छाँटने का चरण नहीं चलता, और कोई इमेज नहीं भेजी गई। मूल फ़ाइल जस की तस है।"),
            java.util.Map.entry("ar-SA", "مع «النموذج الافتراضي» المختار حاليًا في الإعدادات، لا يعمل فرز الصور ومقاطع الفيديو، ولم تُرسَل أي صور. الملف الأصلي باقٍ كما هو."));

    static final java.util.Map<String, String> ROUTE_NO_FILTER = java.util.Map.ofEntries(
            java.util.Map.entry("zh-CN", "当前 AI 连接无法为默认模型附加所需的数据处理设置（例如使用了自定义 API 地址），版面检查未运行，也没有发送任何内容。请在设置中换一个「默认模型」，或联系管理员。"),
            java.util.Map.entry("zh-TW", "目前的 AI 連線無法為預設模型附加所需的資料處理設定（例如使用了自訂 API 位址），版面檢查未執行，也沒有傳送任何內容。請在設定中換一個「預設模型」，或聯絡管理員。"),
            java.util.Map.entry("en-US", "The current AI connection cannot apply the data-handling settings your default model needs (for example, a custom API address is in use), so the layout check did not run and nothing was sent. In Settings, choose a different Default Model, or ask your administrator."),
            java.util.Map.entry("ja-JP", "現在の AI 接続では、デフォルトモデルに必要なデータ処理設定を適用できません（カスタム API アドレスを使用している場合など）。そのためレイアウトチェックは実行されず、何も送信されていません。設定で別の「デフォルトモデル」を選ぶか、管理者にお問い合わせください。"),
            java.util.Map.entry("ko-KR", "현재 AI 연결에서는 기본 모델에 필요한 데이터 처리 설정을 적용할 수 없어(예: 사용자 지정 API 주소 사용) 레이아웃 검사를 실행하지 않았으며, 아무 내용도 전송하지 않았습니다. 설정에서 다른 ‘기본 모델’을 선택하거나 관리자에게 문의하세요."),
            java.util.Map.entry("th-TH", "การเชื่อมต่อ AI ปัจจุบันใช้การตั้งค่าการจัดการข้อมูลที่โมเดลเริ่มต้นต้องการไม่ได้ (เช่น ใช้ที่อยู่ API แบบกำหนดเอง) จึงไม่ได้ตรวจเลย์เอาต์และไม่มีการส่งข้อมูลใด ๆ โปรดเลือก “โมเดลเริ่มต้น” อื่นในการตั้งค่า หรือติดต่อผู้ดูแลระบบ"),
            java.util.Map.entry("ms-MY", "Sambungan AI semasa tidak dapat menggunakan tetapan pengendalian data yang diperlukan oleh model lalai anda (contohnya, alamat API tersuai sedang digunakan), jadi semakan susun atur tidak dijalankan dan tiada apa-apa dihantar. Dalam Tetapan, pilih “Model Lalai” lain atau hubungi pentadbir anda."),
            java.util.Map.entry("id-ID", "Koneksi AI saat ini tidak dapat menerapkan pengaturan penanganan data yang dibutuhkan model default Anda (misalnya, alamat API kustom sedang digunakan), sehingga pemeriksaan tata letak tidak dijalankan dan tidak ada yang dikirim. Di Pengaturan, pilih “Model Default” lain atau hubungi administrator Anda."),
            java.util.Map.entry("vi-VN", "Kết nối AI hiện tại không áp dụng được cài đặt xử lý dữ liệu mà mô hình mặc định cần (ví dụ: đang dùng địa chỉ API tùy chỉnh), nên chưa kiểm tra bố cục và không có nội dung nào được gửi đi. Trong Cài đặt, hãy chọn “Mô hình mặc định” khác hoặc liên hệ quản trị viên."),
            java.util.Map.entry("fr-FR", "La connexion IA actuelle ne peut pas appliquer les paramètres de traitement des données requis par votre modèle par défaut (par exemple, une adresse API personnalisée est utilisée) ; la vérification de la mise en page n’a donc pas été effectuée et rien n’a été envoyé. Dans les paramètres, choisissez un autre « Modèle par défaut », ou contactez votre administrateur."),
            java.util.Map.entry("de-DE", "Die aktuelle KI-Verbindung kann die für Ihr Standardmodell nötigen Einstellungen zur Datenverarbeitung nicht anwenden (zum Beispiel, weil eine eigene API-Adresse verwendet wird). Die Layoutprüfung wurde daher nicht ausgeführt und nichts wurde gesendet. Wählen Sie in den Einstellungen ein anderes „Standardmodell“ oder wenden Sie sich an Ihren Administrator."),
            java.util.Map.entry("es-ES", "La conexión de IA actual no puede aplicar la configuración de tratamiento de datos que necesita su modelo predeterminado (por ejemplo, se usa una dirección de API personalizada), por lo que la comprobación del diseño no se ha realizado y no se ha enviado nada. En Configuración, elija otro «Modelo predeterminado» o consulte a su administrador."),
            java.util.Map.entry("pt-BR", "A conexão de IA atual não consegue aplicar as configurações de tratamento de dados exigidas pelo seu modelo padrão (por exemplo, um endereço de API personalizado está em uso); por isso, a verificação de layout não foi executada e nada foi enviado. Nas Configurações, escolha outro “Modelo Padrão” ou fale com o seu administrador."),
            java.util.Map.entry("it-IT", "La connessione IA attuale non può applicare le impostazioni di trattamento dei dati richieste dal modello predefinito (ad esempio perché è in uso un indirizzo API personalizzato), quindi il controllo del layout non è stato eseguito e non è stato inviato nulla. Nelle impostazioni, scegli un altro “Modello predefinito” oppure rivolgiti all’amministratore."),
            java.util.Map.entry("ru-RU", "Текущее подключение к ИИ не может применить настройки обработки данных, нужные модели по умолчанию (например, используется собственный адрес API), поэтому проверка макета не выполнена и ничего не отправлено. В настройках выберите другую «Модель по умолчанию» или обратитесь к администратору."),
            java.util.Map.entry("el-GR", "Η τρέχουσα σύνδεση ΤΝ δεν μπορεί να εφαρμόσει τις ρυθμίσεις χειρισμού δεδομένων που χρειάζεται το προεπιλεγμένο μοντέλο σας (για παράδειγμα, χρησιμοποιείται προσαρμοσμένη διεύθυνση API), οπότε ο έλεγχος διάταξης δεν εκτελέστηκε και δεν στάλθηκε τίποτα. Στις Ρυθμίσεις, επιλέξτε άλλο «Προεπιλεγμένο Μοντέλο» ή επικοινωνήστε με τον διαχειριστή σας."),
            java.util.Map.entry("tr-TR", "Geçerli yapay zekâ bağlantısı, varsayılan modelinizin gerektirdiği veri işleme ayarlarını uygulayamıyor (örneğin özel bir API adresi kullanılıyor); bu nedenle düzen denetimi yapılmadı ve hiçbir şey gönderilmedi. Ayarlar’da başka bir “Varsayılan model” seçin veya yöneticinize başvurun."),
            java.util.Map.entry("nl-NL", "De huidige AI-verbinding kan de instellingen voor gegevensverwerking die uw standaardmodel nodig heeft niet toepassen (bijvoorbeeld omdat een eigen API-adres wordt gebruikt). De opmaakcontrole is daarom niet uitgevoerd en er is niets verzonden. Kies in Instellingen een ander ‘Standaardmodel’ of neem contact op met uw beheerder."),
            java.util.Map.entry("hi-IN", "मौजूदा AI कनेक्शन आपके डिफ़ॉल्ट मॉडल के लिए ज़रूरी डेटा-प्रबंधन सेटिंग लागू नहीं कर सकता (उदाहरण के लिए, कस्टम API पता इस्तेमाल हो रहा है), इसलिए लेआउट जाँच नहीं चली और कुछ भी नहीं भेजा गया। सेटिंग्स में कोई दूसरा “डिफ़ॉल्ट मॉडल” चुनें या अपने व्यवस्थापक से संपर्क करें।"),
            java.util.Map.entry("ar-SA", "لا يستطيع اتصال الذكاء الاصطناعي الحالي تطبيق إعدادات معالجة البيانات التي يحتاجها نموذجك الافتراضي (مثلًا عند استخدام عنوان API مخصص)، لذلك لم يُجرَ فحص التخطيط ولم يُرسَل أي شيء. اختر في الإعدادات «نموذجًا افتراضيًا» آخر، أو تواصل مع المسؤول."));

    /** One explicit writing request: bounded transport, no cache, no provider fallback. */
    public CancellableStreamingChatModel getWritingModel(java.time.Duration timeout) {
        return createWritingModel(timeout, false, null);
    }

    /** Automatic generation retains the selected main model and its configured reasoning. */
    public CancellableStreamingChatModel getAutomaticWritingModel(java.time.Duration timeout) {
        return createWritingModel(timeout, true, null);
    }

    /** Two independent writing reviewers; their reasoning does not inherit the chat model's setting. */
    public CancellableStreamingChatModel getAutomaticWritingReviewModel(java.time.Duration timeout, int reviewer) {
        if (reviewer != 0 && reviewer != 1) throw new IllegalArgumentException("Unknown automatic writing reviewer");
        if (usesOwnAccount()) {
            java.util.List<String> reviewers = ownAiRouting.automaticReviewModels();
            if (reviewers.size() < 2) {
                throw new com.checkba.exception.FeatureNotConfiguredException("writing-model",
                        com.checkba.service.LangText.of(
                                "自动补全需要两个不同的模型互相核对；当前 AI 账户只有一个",
                                "Automatic completion needs two different models to check each other; this AI account has only one"));
            }
            return createWritingModel(timeout, true, reviewers.get(reviewer));
        }
        String model = switch (reviewer) {
            case 0 -> AllowedModels.KIMI_K3.getModelId();
            // Qwen3.8 Max has no approved host on the international platform: every request was refused, and one
            // failed review hides the suggestion (dev-board#2823)
            case 1 -> intlPlatform() ? INTL_SECOND_REVIEWER : AllowedModels.QWEN_3_8_MAX.getModelId();
            default -> throw new IllegalArgumentException("Unknown automatic writing reviewer");
        };
        if (bailianWritingReview()) {
            model = reviewer == 0 ? "qwen3.8-max" : "qwen3.8-flash";
            if (!platformModelCatalog.contains(model) && platformModelCatalog.helper(model) == null) {
                throw new com.checkba.service.account.AccountException(
                        com.checkba.service.account.AccountException.Kind.CONFLICT,
                        com.checkba.service.LangText.of("当前平台缺少自动补全审读模型，请稍后重试",
                                "An autocomplete review model is unavailable on this platform. Retry later"));
            }
        }
        return createWritingModel(timeout, true, model);
    }

    /**
     * Display names of the two autocomplete reviewers, from the same condition that picks them. The
     * consent text in the autocomplete panel names these, so it can't drift from where the text goes
     * (patrol 20261202-2010: the China platform was told "Kimi K3", which it never uses).
     */
    public java.util.List<String> automaticWritingReviewModelNames() {
        if (usesOwnAccount()) {
            return ownAiRouting.activeProvider().map(p -> ownAiRouting.automaticReviewModels().stream()
                    .map(p::modelDisplayName).toList()).orElse(java.util.List.of());
        }
        if (bailianWritingReview()) return java.util.List.of("Qwen3.8 Max", "Qwen3.8 Flash");
        return java.util.List.of("Kimi K3", intlPlatform() ? "Grok 4.3" : "Qwen3.8 Max");
    }

    /** Second autocomplete reviewer on the international platform channel; {@code legal/PRIVACY.md} names it. */
    private static final String INTL_SECOND_REVIEWER = "x-ai/grok-4.3";

    private boolean bailianWritingReview() {
        return usesProviderCatalog() && platformAiChannel.isBailian();
    }

    /**
     * 决策辅助（工具预选）这个通道上会不会真的跑（巡检 1203-0430）。legal/PRIVACY.md：只走 OpenRouter，
     * 百炼平台通道不调用 Jev。判据与自动补全审读模型同源（{@link #bailianWritingReview()}），
     * 经 /api/ai/config 的 decisionAssistAvailable 下发，界面据此禁用开关，编排器据此不建决策上下文。
     */
    public boolean decisionAssistAvailable() {
        return !bailianWritingReview() && !usesOwnAccount();
    }

    /**
     * Due-diligence reference images are not offered on the international platform channel (dev-board#2820; image
     * quality: #2822). Sent with the checklist, so the client asks the server that would run the job.
     */
    public boolean referenceImagesAvailable() {
        return !intlPlatform();
    }

    private CancellableStreamingChatModel createWritingModel(java.time.Duration timeout, boolean automatic, String reviewModel) {
        if (timeout == null || timeout.isZero() || timeout.isNegative()) {
            throw new IllegalArgumentException("Writing request deadline expired");
        }
        long started = System.nanoTime();
        if (usesOwnAccount()) {
            String own = reviewModel != null ? reviewModel : automatic ? resolveDefaultModel() : ownAiRouting.auxModel();
            CancellableStreamingChatModel ownModel = ownAiRouting.streaming(own, timeout);
            recordModelUse(AiModelProperties.Provider.OWN_ACCOUNT.name(), ownModel.modelName(), true);
            return ownModel;
        }
        String requestedModel = reviewModel != null ? reviewModel : automatic ? resolveDefaultModel() : validatedAuxModelId();
        // 国内站的审读模型由本类点名、上面已查过官网提供；它可能不在菜单里，不能再按菜单解析
        boolean named = reviewModel != null && bailianWritingReview();
        if (usesProviderCatalog() && !named) requestedModel = platformModelCatalog.resolve(requestedModel);
        // the platform catalogue was checked just above; the reviewer may be a model the lists leave out (notOffered)
        if (automatic && !usesProviderCatalog() && !AllowedModels.isAllowed(requestedModel)) {
            throw new com.checkba.exception.FeatureNotConfiguredException("ai-default-model",
                    "当前主模型不在可用模型清单内，请在设置中重新选择；未改用辅助模型");
        }
        ResolvedTarget target = named ? new ResolvedTarget(AiModelProperties.Provider.AWD_CLOUD, reviewModel) : resolveTarget(requestedModel, true);
        if (target.channel() == AiModelProperties.Provider.OLLAMA) {
            throw new com.checkba.exception.FeatureNotConfiguredException("writing-model",
                    "当前本地模型通道暂不支持可取消的写作续写；未改用云端模型");
        }
        if (automatic && !java.util.Objects.equals(requestedModel, target.modelId())) {
            throw new com.checkba.exception.FeatureNotConfiguredException("ai-default-model",
                    "当前通道无法使用所选写作模型；未改用其他模型");
        }
        boolean platform = target.channel() == AiModelProperties.Provider.AWD_CLOUD;
        PlatformAiKeyService.Resolved connection = platform ? platformConnection(target.modelId()) : null;
        String key = platform ? connection.apiKey() : resolveOpenRouterApiKey();
        String baseUrl = platform ? platformBaseUrl(connection) : resolveOpenRouterBaseUrl();
        recordModelUse(target.channel().name(), target.modelId(), true);
        OpenRouterStreamingChatModel model = new OpenRouterStreamingChatModel(key, baseUrl, target.modelId(), remainingTimeout(timeout, started),
                aiModelProperties.getOpenRouter().getMaxRequestsPerHost(), reviewModel != null ? (AllowedModels.KIMI_K3.getModelId().equals(reviewModel) ? "high" : "low") : automatic ? reasoningEffortFor(target.modelId()) : null,
                platform && connection.bailian() ? null : forEndpoint(baseUrl, automatic ? providerRoutingFor(target.modelId(), platform)
                        : zdrRoutingFor(target.modelId(), platform)));
        if (platform && !connection.bailian()) model.withPlatformChannel();
        if (platform && connection.bailian()) model.withWebsiteGateway();
        atStandardPrice(model, baseUrl, platform && !connection.bailian());
        return platform ? model.withBeforeSend(sendGate(target.modelId())).withPersonCountries(callCountries(key, target.modelId())) : model;
    }

    /**
     * provider 对象只发给 OpenRouter（含国际站云后端的中转 /openrouter-relay，与 pptx-service 的 is_openrouter
     * 同一口径）。自备 Key 的用户可以填别的 OpenAI 兼容地址，那边不认这个字段，严格的会整条 400。
     */
    public static boolean isOpenRouterEndpoint(String baseUrl) {
        if (baseUrl == null || baseUrl.isBlank()) return false;
        try {
            java.net.URI uri = java.net.URI.create(baseUrl.trim());
            String host = uri.getHost();
            String path = uri.getPath() == null ? "" : uri.getPath().replaceAll("/+$", "");
            return "openrouter.ai".equalsIgnoreCase(host)
                    || com.checkba.brand.BrandConfig.get().isHost(host, "intl", "cloudBackend") && "/openrouter-relay/api/v1".equals(path);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /**
     * 自己调 /chat/completions 的外部进程（AI PPT 的 pptx-service）要带的 OpenRouter provider 对象（JSON 文本）；
     * 与本进程的后台调用同一口径（名单、端点、awdai_/百炼排除）。不适用返回 null。
     */
    public String privacyProviderJson(String modelId, String apiKey, String baseUrl, boolean bailian) {
        if (bailian || apiKey == null || apiKey.startsWith("awdai_")) return null;
        OpenRouterStreamingChatModel.ProviderRouting routing = forEndpoint(baseUrl, zdrRoutingFor(modelId));
        if (routing == null) return null;
        try {
            String body = OpenRouterStreamingChatModel.withProviderRouting("{}", routing);
            if (intlPlatform() && standardPrices != null) {
                body = OpenRouterStreamingChatModel.withMaxPrice(body, standardPrices.ofToday(modelId));
            }
            return new com.fasterxml.jackson.databind.ObjectMapper().readTree(body).get("provider").toString();
        } catch (java.io.IOException | RuntimeException e) {
            throw new IllegalStateException("Cannot build the provider routing for " + modelId, e);
        }
    }

    private OpenRouterStreamingChatModel.ProviderRouting forEndpoint(
            String baseUrl, OpenRouterStreamingChatModel.ProviderRouting routing) {
        return routing != null && acceptsProviderRouting(baseUrl) ? routing : null;
    }

    private boolean acceptsProviderRouting(String baseUrl) {
        return isOpenRouterEndpoint(baseUrl) || baseUrl != null && baseUrl.equals(openRouterEndpointForTest);
    }

    /** 测试用：把本地假服务器当成 OpenRouter 端点（生产代码从不设置）。 */
    private volatile String openRouterEndpointForTest;

    void treatAsOpenRouterEndpointForTest(String baseUrl) {
        this.openRouterEndpointForTest = baseUrl;
    }

    /** The model is on {@code ai.provider-routing.zdr-models}: every OpenRouter call carries {@code provider.zdr=true}. */
    public boolean isZdrForced(String modelId) {
        if (modelId != null && intlPlatform()) return true; // intl: every request is zero-retention
        return providerRoutingProperties != null && modelId != null && providerRoutingProperties.zdr(modelId.trim());
    }

    /** 非自动写作（评审/辅助模型）不带排序偏好，但隐私路由（零留存 / 优先供应商）照样带。 */
    private OpenRouterStreamingChatModel.ProviderRouting zdrRoutingFor(String modelId) {
        return zdrRoutingFor(modelId, intlPlatform());
    }

    /** @param intl the request goes over the international platform channel (platform key, not Bailian) */
    OpenRouterStreamingChatModel.ProviderRouting zdrRoutingFor(String modelId, boolean intl) {
        com.checkba.config.AiProviderRoutingProperties r = providerRoutingProperties;
        OpenRouterStreamingChatModel.ProviderRouting base = r == null ? null
                : OpenRouterStreamingChatModel.ProviderRouting.privacyOnly(r.zdr(modelId), r.preferredProviders(modelId));
        return intl ? intlRouting(modelId, base) : base;
    }

    /** zdr + data_collection=deny + only + ignore on top of {@code base} (platform.intl). */
    OpenRouterStreamingChatModel.ProviderRouting intlRouting(String modelId,
                                                            OpenRouterStreamingChatModel.ProviderRouting base) {
        com.checkba.config.PlatformIntlProperties p = intlProps();
        return OpenRouterStreamingChatModel.ProviderRouting.intl(base, p.only(modelId), p.ignore());
    }

    /** intl platform requests that must not go out without a host list: throws instead (dev-board#2820). */
    private OpenRouterStreamingChatModel.ProviderRouting requireIntlRouting(String modelId, String baseUrl) {
        OpenRouterStreamingChatModel.ProviderRouting routing = forEndpoint(baseUrl, zdrRoutingFor(modelId, true));
        if (routing == null || routing.only().isEmpty()) {
            log.warn("Request not sent: no host list for model={} or the endpoint takes no provider settings (platform.intl)", modelId);
            throw new IllegalStateException("The platform.intl provider settings cannot be applied to " + modelId);
        }
        return routing;
    }

    /**
     * Body of a request sent with {@link #decisionCredentials} instead of a model from this factory (tool preselection,
     * due-diligence reference image). International platform channel: the same provider settings as chat, or an
     * IllegalStateException and nothing is sent. Own keys and the awdai_ gateway: the body as given.
     */
    public String withPlatformRouting(String body, String modelId, DecisionCredentials credentials) {
        if (!credentials.platform() || credentials.apiKey() == null || credentials.apiKey().startsWith("awdai_")) return body;
        return OpenRouterStreamingChatModel.withProviderRouting(body, requireIntlRouting(modelId, credentials.baseUrl()));
    }

    /**
     * Model for feedback triage (our own optimizer process). International platform channel: only a model with a host
     * list; a partner firm's awdai_ gateway key goes to the gateway as before. Own OpenRouter key: always
     * data_collection=deny (legal/PRIVACY.md: feedback is not used for training), plus zdr where the
     * model is known to have a zero-retention host; without these settings nothing is sent. Every other own-key call
     * is unchanged.
     */
    public ChatLanguageModel getFeedbackTriageModel(String modelId) {
        if (intlPlatform() && !platformConnection(resolveEffectiveModelId(modelId)).apiKey().startsWith("awdai_"))
            requireIntlRouting(resolveEffectiveModelId(modelId), aiModelProperties.getOpenRouter().getBaseUrl());
        ResolvedTarget target = resolveTarget(modelId, true);
        if (target.channel() != AiModelProperties.Provider.OPENROUTER) return getChatModel(modelId);
        String id = target.modelId(), apiKey = resolveOpenRouterApiKey(), baseUrl = resolveOpenRouterBaseUrl();
        requireByokKey(apiKey);
        if (apiKey.startsWith("awdai_") || !acceptsProviderRouting(baseUrl))
            throw new IllegalStateException("Feedback triage needs an OpenRouter key and address: data_collection=deny cannot be sent otherwise");
        OpenRouterStreamingChatModel.ProviderRouting base = zdrRoutingFor(id, false);
        java.util.List<String> order = base == null ? java.util.List.of() : base.order();   // preferred-providers: zero-retention hosts
        OpenRouterStreamingChatModel.ProviderRouting routing = new OpenRouterStreamingChatModel.ProviderRouting(null,
                java.util.List.of(), true, 0, isZdrForced(id) || !intlProps().only(id).isEmpty() || !order.isEmpty(),
                order, java.util.List.of(), java.util.List.of(), true);
        recordModelUse(target.channel().name(), id, false);
        java.time.Duration timeout = aiModelProperties.getOpenRouter().getTimeout();
        return DsmlSafeChatModel.of(new StreamBackedChatModel(new OpenRouterStreamingChatModel(apiKey, baseUrl, id, timeout,
                aiModelProperties.getOpenRouter().getMaxRequestsPerHost(), zdrHelperReasoningEffort(id), routing),
                timeout, null, BYOK_BACKGROUND_ATTEMPTS), id);
    }

    /**
     * 后台非流式调用（起标题、摘要、记忆、解析……）也带隐私路由：langchain4j 0.36 的 OpenAiChatModel 加不了
     * 请求体字段，名单内模型改走 {@link StreamBackedChatModel}。awdai_ 网关丢弃 provider 偏好、百炼不是 OpenRouter，
     * 都不换；名单外返回 null，调用方照旧建 OpenAiChatModel（请求体逐字不变）。
     */
    private ChatLanguageModel privacyRoutedChatModel(String apiKey, String baseUrl, String modelId,
                                                     java.time.Duration timeout, Integer maxOutputTokens, boolean bailian,
                                                     boolean platform) {
        return privacyRoutedChatModel(apiKey, baseUrl, modelId, timeout, maxOutputTokens, bailian, 1, platform);
    }

    /**
     * 自备密钥、不限时的后台调用最多发几次（dev-board#2319）：与名单外模型走的 OpenAiChatModel 默认值（3 次）一致。
     * 限时调用与平台通道照旧只发一次（同文件里的 maxRetries(0)）：前者由调用方按预算重试，后者不重放扣费不明的请求。
     */
    private static final int BYOK_BACKGROUND_ATTEMPTS = 3;

    private ChatLanguageModel privacyRoutedChatModel(String apiKey, String baseUrl, String modelId,
                                                     java.time.Duration timeout, Integer maxOutputTokens, boolean bailian,
                                                     int maxAttempts, boolean platform) {
        if (bailian || apiKey == null || apiKey.startsWith("awdai_")) return null;
        OpenRouterStreamingChatModel.ProviderRouting routing = forEndpoint(baseUrl, zdrRoutingFor(modelId, platform));
        if (routing == null) return null;
        OpenRouterStreamingChatModel transport = new OpenRouterStreamingChatModel(apiKey, baseUrl, modelId,
                timeout, aiModelProperties.getOpenRouter().getMaxRequestsPerHost(), zdrHelperReasoningEffort(modelId), routing);
        if (platform) transport.withDefaultOutputCap(INTL_PLATFORM_OUTPUT_CAP).withPlatformChannel().withBeforeSend(sendGate(modelId));   // bailian/awdai_ returned null above
        atStandardPrice(transport, baseUrl, platform);
        return DsmlSafeChatModel.of(new StreamBackedChatModel(transport, timeout, maxOutputTokens, maxAttempts), modelId);
    }

    /**
     * 零留存辅助模型的后台调用关思考（dev-board#2295）：zdr=true 的池子里 Cohere / Relace 对 deepseek-v4-flash 默认开思考，
     * 有输出上限时思考会把上限用光、正文为空；无上限时只是更慢更贵。2026-12-12 实测三家（含流式）都认 effort=none，
     * 思考 token 为 0。只管 {@code zdr-helper-model} 这一个模型的后台非流式调用；对话与子 Agent 的流式请求不变。
     */
    String zdrHelperReasoningEffort(String modelId) {
        String helper = providerRoutingProperties == null ? null : providerRoutingProperties.getZdrHelperModel();
        return helper != null && modelId != null && helper.trim().equalsIgnoreCase(modelId.trim()) ? "none" : null;
    }

    private static java.time.Duration remainingTimeout(java.time.Duration budget, long started) {
        java.time.Duration remaining = budget.minusNanos(System.nanoTime() - started);
        if (remaining.isZero() || remaining.isNegative()) {
            throw new IllegalStateException("Auxiliary request deadline expired");
        }
        return remaining;
    }

    /**
     * 本轮真正会被发出去的通道与模型 id。
     *
     * <p><b>为什么要有这个方法</b>：请求里带的 modelId **不等于**实际发出去的模型。本类有三条
     * 静默改写路径（非白名单回落默认模型、显式本地档忽略云端模型、平台通道回落），每条都只
     * {@code log.warn} 一行。凡是「按模型能力做决定」的调用方（视觉判定、故障转移收窄）如果按
     * 请求里那个 id 判，就会得出与实际不符的结论——把 image 内容块发给一个读不了图的模型，
     * 换来一个英文 400。这正是三档改造要消灭的「显示与实际不一致」。
     *
     * <p><b>零漂移是硬要求</b>：{@link #getChatModel(String)} 与
     * {@link #getStreamingChatModel(String)} 都改成先调本方法再按通道分派，所以判定顺序
     * （平台通道短路 → 显式本地短路 → 白名单短路 → provider 分流）只有这一份实现。
     * 不许在别处复制一份「和工厂一样的解析」。
     *
     * @param logFallback 是否打回落警告。只有真的要建模型时才打；纯能力探测传 false，
     *                    否则同一轮会把同一条警告打两遍。
     */
    public ResolvedTarget resolveTarget(String modelId, boolean logFallback) {
        AiModelProperties.Provider provider = resolveProvider();
        boolean isAuto = SmartModelRouter.isAutoModel(modelId);
        String targetModel = (modelId == null || modelId.isEmpty())
                ? "default"
                : (isAuto ? resolveDefaultModel() : AllowedModels.canonicalModelId(modelId));

        if (provider == AiModelProperties.Provider.MOCK) {
            return new ResolvedTarget(AiModelProperties.Provider.MOCK, MockChatModel.MODEL_ID);
        }

        // Own account: an older conversation may carry another provider's model; it becomes this account's default
        if (provider == AiModelProperties.Provider.OWN_ACCOUNT) {
            return new ResolvedTarget(AiModelProperties.Provider.OWN_ACCOUNT, ownAiRouting.modelFor(isAuto ? null : modelId));
        }

        // 平台通道必须先于白名单短路判定：白名单模型走的是 BYOK 的 OpenRouter key，
        // 而平台通道用的是官网 provision 的 key，两者不能混
        if (provider == AiModelProperties.Provider.AWD_CLOUD) {
            return new ResolvedTarget(AiModelProperties.Provider.AWD_CLOUD,
                    guardPlatform(resolvePlatformModel(targetModel, logFallback)));
        }

        // 显式选了本地档时必须先于白名单短路判定：那是在明确表达「内容不出这台机器」，
        // 法律文书场景下那是产品承诺、不是偏好。而白名单判定原本排在前面，只要 modelId
        // 恰好在白名单里就一律被拽去 OpenRouter；更要命的是辅助模型的默认 id
        // （qwen/qwen3.7-flash）本身就在白名单里——OLLAMA 档下每一次辅助调用都在走云端。
        if (isExplicitLocalProvider()) {
            String local = resolveOllamaModelName();
            if (logFallback && !"default".equals(targetModel) && !isAuto && AllowedModels.isAllowed(targetModel)) {
                log.warn("供应商为本地 OLLAMA，忽略云端模型 '{}'，改用本地模型 {}", targetModel, local);
            }
            return new ResolvedTarget(AiModelProperties.Provider.OLLAMA, local);
        }

        if (AllowedModels.isAllowed(targetModel)) {
            return new ResolvedTarget(AiModelProperties.Provider.OPENROUTER, targetModel);
        }

        // 供应商为 OPENROUTER 时，空/非白名单的 modelId 统一走 OpenRouter 默认模型，
        // 不能回退本地 Ollama（用户可能根本没装，导致 Connection refused）
        if (provider == AiModelProperties.Provider.OPENROUTER) {
            String defaultModel = resolveDefaultModel();
            if (logFallback && !"default".equals(targetModel)) {
                log.warn("Model '{}' is not in the allowed list, falling back to OpenRouter default: {}",
                        targetModel, defaultModel);
            }
            return new ResolvedTarget(AiModelProperties.Provider.OPENROUTER, defaultModel);
        }

        // 剩下只有 OLLAMA 一档（本地/实验，只支持 ASK 模式）
        return new ResolvedTarget(AiModelProperties.Provider.OLLAMA, resolveOllamaModelName());
    }

    // ==================== closed-weight region rule (item 302) ====================

    /** Region policy. Field-injected: tests build this class by hand (null = shipped lists, no observed region). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private AiRegionPolicy aiRegionPolicy;

    void setAiRegionPolicyForTest(AiRegionPolicy p) { this.aiRegionPolicy = p; }

    public AiRegionPolicy regionPolicy() {
        AiRegionPolicy p = aiRegionPolicy;
        if (p == null) aiRegionPolicy = p = AiRegionPolicy.withDefaults();
        return p;
    }

    /**
     * Final guard on the platform channel: a closed-weight id the rule denies is never sent (intl default instead).
     * cn (Bailian) has no closed-weight models and is left alone.
     */
    private String guardPlatform(String modelId) {
        if (!AiRegionPolicy.isClosedWeight(modelId) || regionPolicy().allowsPlatform(modelId)) return modelId;
        if (platformAiChannel != null && platformAiChannel.isBailian()) return modelId;
        String fallback = intlDefaultModel();
        log.info("Model {} is not available in this region, using {}", modelId, fallback);
        return fallback;
    }

    /** 本轮真正生效的模型 id（不打回落警告）。能力判定一律用它，不要用请求里那个。 */
    public String resolveEffectiveModelId(String modelId) {
        return resolveTarget(modelId, false).modelId();
    }

    /**
     * 本轮真正生效的模型支不支持视觉输入。
     *
     * <p>本地 Ollama 档恒返回 false：它的模型 id 不在 {@link AllowedModels} 白名单里
     * （{@code llama3} 之类），而且 langchain4j-ollama 走的是另一套图片编组，与 OpenAI 兼容层
     * 不共享代码，本次不接。
     */
    public boolean effectiveModelSupportsVision(String modelId) {
        ResolvedTarget target = resolveTarget(modelId, false);
        if (target.channel() == AiModelProperties.Provider.OWN_ACCOUNT) {
            return ownAiRouting.activeProvider().map(p -> p.supportsVision(target.modelId())).orElse(false);
        }
        if (target.channel() == AiModelProperties.Provider.AWD_CLOUD && platformModelCatalog != null) {
            PlatformModelCatalog.Model model = platformModelCatalog.model(target.modelId());
            return model != null && model.supportsVision();
        }
        return target.channel() != AiModelProperties.Provider.OLLAMA && AllowedModels.supportsVision(target.modelId());
    }

    public int platformContextBudget(String modelId, int configuredBudget, double headroom) {
        if (!usesProviderCatalog()) return configuredBudget;
        var model = platformModelCatalog.model(resolveEffectiveModelId(modelId));
        if (model == null || model.contextLength() <= 0) {
            throw new com.checkba.service.account.AccountException(
                    com.checkba.service.account.AccountException.Kind.MALFORMED,
                    com.checkba.service.LangText.of("模型目录缺少上下文容量，请稍后重试",
                            "The model catalogue is missing context capacity. Retry later"));
        }
        return Math.min(configuredBudget, Math.max(1, (int) Math.floor(model.contextLength() * headroom)));
    }

    public boolean effectiveModelSupportsTools(String modelId) {
        if (usesOwnAccount()) return !ownAiRouting.askOnly();
        if (!usesProviderCatalog()) return true;
        PlatformModelCatalog.Model model = platformModelCatalog.model(resolveEffectiveModelId(modelId));
        return model != null && model.supportsTools();
    }

    /**
     * 哪些通道的系统提示只讲原生工具协议（gap P2）。逗号分隔的 {@link AiModelProperties.Provider} 名，
     * 留空 = 全部沿用 XML 文本协议的提示。OLLAMA 不在默认值里：本地模型的原生工具调用不可靠。
     */
    @org.springframework.beans.factory.annotation.Value("${ai.prompt.native-protocol:AWD_CLOUD,OPENROUTER,OWN_ACCOUNT}")
    private String nativeProtocolProviders;

    /** 本轮实际生效的通道与模型是否只用原生工具协议（提示里不再教 XML 文本调用；解析器仍兜底）。 */
    public boolean nativeToolProtocol(String modelId) {
        if (nativeProtocolProviders == null || nativeProtocolProviders.isBlank()) return false;
        String channel = resolveTarget(modelId, false).channel().name();
        return java.util.Arrays.stream(nativeProtocolProviders.split(","))
                .anyMatch(p -> p.trim().equalsIgnoreCase(channel))
                && effectiveModelSupportsTools(modelId);
    }

    public void ensureToolCapableModel(String modelId) {
        if (!effectiveModelSupportsTools(modelId)) {
            throw new com.checkba.service.account.AccountException(
                    com.checkba.service.account.AccountException.Kind.CONFLICT,
                    com.checkba.service.LangText.of("所选模型不支持工具，请改用问答模式或选择支持工具的模型",
                            "This model does not support tools. Use Ask mode or choose a tool-capable model"));
        }
    }

    /** 解析结果：本轮走哪个通道、用哪个模型 id。 */
    public record ResolvedTarget(AiModelProperties.Provider channel, String modelId) {
    }

    /**
     * 获取或创建 ChatLanguageModel。
     * @param modelId 前端传来的模型ID (e.g. "anthropic/claude-3.5-sonnet")。如果是 null，使用默认配置。
     * @return ChatLanguageModel 实例
     */
    public ChatLanguageModel getChatModel(String modelId) {
        ResolvedTarget target = resolveTarget(modelId, true);
        return handOut(switch (target.channel()) {
            case AWD_CLOUD -> getOrCreatePlatformModel(target.modelId());
            case OLLAMA -> getOrCreateOllamaModel(target.modelId());
            case MOCK -> MockChatModel.INSTANCE;
            case OWN_ACCOUNT -> {
                recordModelUse(target.channel().name(), target.modelId(), false);
                yield DsmlSafeChatModel.of(ownAiRouting.blocking(target.modelId()), target.modelId());
            }
            default -> getOrCreateOpenRouterModel(target.modelId());
        }, target.modelId());
    }

    private ChatLanguageModel getOrCreateOpenRouterModel(String modelId) {
        recordModelUse("OPENROUTER", modelId, false);
        String cacheKey = "openrouter:" + modelId;
        return modelCache.computeIfAbsent(cacheKey, k -> {
            log.info("Creating new OpenRouter ChatModel instance for: {}", modelId);
            AiModelProperties.OpenRouter config = aiModelProperties.getOpenRouter();
            
            String apiKey = resolveOpenRouterApiKey();
            String baseUrl = resolveOpenRouterBaseUrl();
            ChatLanguageModel routed = privacyRoutedChatModel(apiKey, baseUrl, modelId, config.getTimeout(), null, false,
                    BYOK_BACKGROUND_ATTEMPTS, false);
            if (routed != null) return routed;
            
            // DeepSeek 写进正文的 DSML 工具调用不原样交给调用方（dev-board#2224）
            return DsmlSafeChatModel.of(OpenAiChatModel.builder()
                    .apiKey(apiKey)
                    .baseUrl(baseUrl)
                    .modelName(modelId)
                    .timeout(config.getTimeout())
                    // logRequests 必须为 false，理由见 streamingModel 的 javadoc（请求体物化）
                    .logRequests(false)
                    .logResponses(false)
                    // Custom Headers for OpenRouter
                    // .defaultRequestProperties(Map.of(
                    //         "HTTP-Referer", "https://checkba.com", // Replace with actual URL
                    //         "X-Title", "Checkba"
                    // ))
                    .build(), modelId);
        });
    }

    // ==================== 平台通道「本产品 云端」 ====================

    /** Explicit platform consumers also use the site catalogue when the desktop default is BYOK/local. */
    private String resolvePlatformModel(String targetModel, boolean logFallback) {
        if (platformModelCatalog != null && platformAiChannel.availableFor(PlatformAiUserScope.current())) {
            if (!"default".equals(targetModel)) return withConsent(platformModelCatalog.resolve(targetModel));
            return withConsent(offeredOrDefault(platformModelCatalog.resolve(
                    getSetting("ai.defaultModel", aiModelProperties.getOpenRouter().getDefaultModel()))));
        }
        // intl: never send a closed-weight id the region rule denies, even without a catalogue (item 302)
        if (AiRegionPolicy.isClosedWeight(targetModel) && !regionPolicy().allowsPlatform(targetModel)
                && (platformAiChannel == null || !platformAiChannel.isBailian())) {
            return AllowedModels.canonicalModelId(intlProps().getDefaultModel().trim());
        }
        if (AllowedModels.isAllowed(targetModel)) return targetModel;
        String defaultModel = resolveDefaultModel();
        if (logFallback && !"default".equals(targetModel)) {
            log.warn("Model '{}' is not in the allowed list, platform channel falls back to: {}",
                    targetModel, defaultModel);
        }
        return defaultModel;
    }

    /**
     * 用默认模型发一条平台 AI 请求会不会被拦，与 {@link #platformConnection} 里的同意闸同一判据；默认模型留在内地就不用问。
     * 给前端在用户开口之前就地征求同意（启动检查、对话里的同意卡），不必等撞上报错再去设置页。
     */
    public boolean crossBorderConsentRequired(Long userId) {
        return resolveProvider() == AiModelProperties.Provider.AWD_CLOUD && consentMissing(userId)
                && !staysInMainland(userId, PlatformAiUserScope.call(userId, this::resolveDefaultModel));
    }

    /** Check before starting asynchronous paid work so callers receive the account error directly. */
    public void ensurePaidAccess(Long userId) {
        if (resolveProvider() == AiModelProperties.Provider.AWD_CLOUD) {
            // 还不知道会用哪个模型：缺同意时只要有一个留在内地的可用就放行，具体调用再各自过闸
            PlatformAiUserScope.run(userId, () -> platformConnection(
                    platformModelCatalog != null && consentMissing(userId) ? withConsent(resolveDefaultModel()) : null));
        }
    }

    /**
     * 平台通道模型每次发送前过的同意闸（撤回立即生效）。用户在建模型时就定下来：发送常在别的线程上，
     * 而带用户密钥的模型按密钥指纹缓存，不会串给别人。
     *
     * <p>只管可能离开中国内地的模型（dev-board#2650）：官网名单里确认留在内地的不需要同意。名单每次发送时现查
     * （目录缓存一分钟），阿里云改口后官网改名单即可，不用发版。
     */
    private Runnable consentGate(String modelId) {
        Runnable consent = consentGate();
        Long userId = PlatformAiUserScope.current();
        return consent == null ? null : () -> { if (!staysInMainland(userId, modelId)) consent.run(); };
    }

    /**
     * Checked before every send and resend on the platform channel: consent, and for closed-weight models the region.
     * The region answer can change or expire between choosing the model and a send (dev-board#2989).
     */
    private Runnable sendGate(String modelId) {
        Runnable gate = consentGate(modelId);
        if (!AiRegionPolicy.isClosedWeight(modelId) || platformAiChannel != null && platformAiChannel.isBailian()) return gate;
        Long userId = PlatformAiUserScope.current();
        Long asker = PlatformAiUserScope.asker();
        return () -> {
            if (!PlatformAiUserScope.callAskedBy(asker, () -> PlatformAiUserScope.call(userId, () -> regionPolicy().allowsPlatform(modelId)))) throw new RegionNotAllowedException(modelId);
            if (gate != null) gate.run();
        };
    }

    /** A closed-weight model may not be sent (any more) from this region. Answered by the backup models. */
    static final class RegionNotAllowedException extends RuntimeException {
        RegionNotAllowedException(String modelId) { super("Model " + modelId + " is not available in this region"); }
    }

    /**
     * International platform: the region stopped allowing {@code modelId} while a turn runs. Returns the model to go on with
     * (the old default, or one that reads pictures), null when nothing changed.
     *
     * @throws RegionNotAllowedException the conversation has pictures and no other model reads them
     */
    public String regionReplacement(String modelId, boolean vision) {
        if (!AiRegionPolicy.isClosedWeight(modelId) || !intlPlatform() || regionPolicy().allowsPlatform(modelId)) return null;
        if (!vision) return intlDefaultModel();
        String reads = platformModelCatalog == null ? null : platformModelCatalog.failover(java.util.List.of(), modelId, java.util.Set.of(), true);
        if (reads == null) throw new RegionNotAllowedException(modelId);
        return reads;
    }

    /**
     * For another process of ours that calls the website gateway itself (pptx-service) and cannot say whom it asks for: on a
     * server always the open-weight default instead of a closed-weight model. Everything else unchanged.
     */
    public String modelForOtherProcess(String modelId) {
        if (!AiRegionPolicy.isClosedWeight(modelId) || regionPolicy().personCountriesForCall() == null
                || !platformAiChannel.apiKey().startsWith("awdai_")) return modelId;
        String preferred = platformModelCatalog.current().defaultModel();
        return AiRegionPolicy.isClosedWeight(preferred) ? intlDefaultModel() : preferred;
    }

    private Runnable consentGate() {
        if (crossBorderConsent == null) return null;
        Long userId = PlatformAiUserScope.current();
        if (platformAiChannel.usesMachineKey(userId)) return crossBorderConsent::requireForPlatformCall;
        if (!platformAiChannel.usesUserKey(userId)) return null;
        boolean exempt = ConsentExemption.active();
        return () -> crossBorderConsent.requireForUserCall(userId, exempt);
    }

    /** 目录里标为留在中国内地；没有标、目录取不到、国际站都算不是。 */
    public boolean staysInMainland(Long userId, String modelId) {
        return platformModelCatalog != null && platformAiChannel.isBailian()
                && PlatformAiUserScope.call(userId, () -> platformModelCatalog.staysInMainland(modelId));
    }

    /** 这个用户此刻用平台 AI 缺不缺同意（与具体模型无关；插件用户按「当场能征求」算）。 */
    private boolean consentMissing(Long userId) {
        if (crossBorderConsent == null) return false;
        if (platformAiChannel.usesMachineKey(userId)) return crossBorderConsent.isRequired();
        return platformAiChannel.usesUserKey(userId) && crossBorderConsent.blocksUser(userId, ConsentExemption.active());
    }

    /** 没有有效的同意，不管这次调用拦不拦：还问不了人的云端功能（{@link ConsentExemption}）也换成留在内地的模型。 */
    private boolean withoutConsent(Long userId) {
        return consentMissing(userId) || crossBorderConsent != null && platformAiChannel.usesUserKey(userId)
                && !platformAiChannel.usesMachineKey(userId) && !crossBorderConsent.hasUserConsent(userId);
    }

    /**
     * 没有同意时不悄悄用可能离开内地的模型：换成一个留在内地的；一个都没有就原样返回，由 {@link #consentGate} 拒绝并说明原因。
     * 用户当面选的模型不走这里——对话入口先用 {@link #requireConsentForModel} 问他。
     */
    private String withConsent(String modelId) {
        Long userId = PlatformAiUserScope.current();
        if (platformModelCatalog == null || !withoutConsent(userId) || platformModelCatalog.staysInMainland(modelId)) return modelId;
        String instead = platformModelCatalog.mainlandInsteadOf(modelId);
        if (instead == null) return modelId;
        log.info("No cross-border consent: using {} instead of {}", instead, modelId);
        return instead;
    }

    /** 用户当面要用这个模型（空 = 默认模型）：它可能离开内地而还没有同意，就当场拒绝，由界面出同意卡。 */
    public void requireConsentForModel(Long userId, String requestedModel) {
        if (resolveProvider() != AiModelProperties.Provider.AWD_CLOUD || SmartModelRouter.isAutoModel(requestedModel)) return;
        PlatformAiUserScope.run(userId, () -> {
            if (!consentMissing(userId)) return;
            String id = platformModelCatalog == null ? requestedModel : platformModelCatalog.resolve(
                    requestedModel == null || requestedModel.isBlank() ? resolveDefaultModel() : requestedModel);
            Runnable gate = consentGate(id);
            if (gate != null) gate.run();
        });
    }

    /** 「改用内地模型」会换到哪个；官网还没有给名单时为 null，界面就不出这个选择。 */
    public PlatformModelCatalog.Model mainlandChoice(Long userId) {
        if (!usesProviderCatalog() || !platformAiChannel.isBailian() || !platformAiChannel.availableFor(userId)) return null;
        try {
            return PlatformAiUserScope.call(userId, () -> {
                String id = platformModelCatalog.mainlandInsteadOf(resolveDefaultModel());
                return id == null ? null : platformModelCatalog.model(id);
            });
        } catch (RuntimeException catalogueUnavailable) { return null; }
    }

    /** 没有人在场的任务这次会不会换模型：换就返回要用的那个（交办照它提交，结果里照它说明）；不换返回 null。 */
    public PlatformModelCatalog.Model unattendedReplacement(Long userId, String requestedModel) {
        if (!usesProviderCatalog() || !platformAiChannel.isBailian()) return null;
        return PlatformAiUserScope.call(userId, () -> {
            // 名单上已经没有的型号不在这里换：交给 requireAssignmentModel 暂停并说明（dev-board#2817）
            boolean named = requestedModel != null && !requestedModel.isBlank() && !"default".equals(requestedModel)
                    && !SmartModelRouter.isAutoModel(requestedModel);
            if (named && !platformModelCatalog.contains(AllowedModels.canonicalModelId(requestedModel))) return null;
            String wanted = platformModelCatalog.resolve(requestedModel), used = withConsent(wanted);
            return used.equals(wanted) ? null : platformModelCatalog.model(used);
        });
    }

    /** 固定用某个模型、换不了别的（做图）：它可能离开内地而还没有同意就拒绝。 */
    public void requireConsentForFixedModel(String modelId) {
        Runnable gate = consentGate(modelId);
        if (gate != null) gate.run();
    }

    /** 国内平台做演示文稿图片与单张图用的模型。 */
    public static final String DOMESTIC_IMAGE_MODEL = "qwen-image-3.0";

    /**
     * 官方做图之前先问同意（dev-board#2863）。排在 {@link #ensurePaidAccess} 之前：那一步在「有内地文本模型可换」时会放行，
     * 并开始查余额、记试用、取密钥；而做图换不了别的模型，不同意就不该在平台留下任何记录。至多读一次模型目录，国际站与自己的账户不管。
     */
    public void requireImageConsent(Long userId) {
        if (resolveProvider() != AiModelProperties.Provider.AWD_CLOUD || !platformAiChannel.isBailian()) return;
        PlatformAiUserScope.run(userId, () -> requireConsentForFixedModel(DOMESTIC_IMAGE_MODEL));
    }

    /**
     * 云端功能（手机采集整理、会话助理、客户问答助手）对这个人要不要出问题，与总开关 {@code ai.user-consent.check} 无关：
     * {@code ask} 还没回答过，而用到的模型可能离开内地；{@code blocked} 说过「不」，又没有留在内地的模型可换；其余 {@code ok}。
     */
    public String cloudConsentState(Long userId) {
        if (crossBorderConsent == null || !crossBorderConsent.appliesToCurrentSite() || !platformAiChannel.usesUserKey(userId)) return "ok";
        return switch (crossBorderConsent.userAnswer(userId)) {
            case "yes" -> "ok";
            case "no" -> hasMainlandModel(userId) ? "ok" : "blocked";
            default -> staysInMainland(userId, PlatformAiUserScope.call(userId, this::resolveDefaultModel))
                    && staysInMainland(userId, captureHelperModel(platformAiChannel.isBailian()))
                    && staysInMainland(userId, VoiceDictationService.DOMESTIC_MODEL) ? "ok" : "ask";   // 录音整理先听写
        };
    }

    private boolean hasMainlandModel(Long userId) {
        if (platformModelCatalog == null || !platformAiChannel.isBailian()) return false;
        try {
            return PlatformAiUserScope.call(userId, () -> platformModelCatalog.mainlandInsteadOf(null) != null);
        } catch (RuntimeException catalogueUnavailable) { return false; }
    }

    /** 没有同意，也没有留在内地的模型可换：后台顺手做的事（自动标签）据此安静跳过。 */
    public boolean blockedWithoutConsent(Long userId) {
        return resolveProvider() == AiModelProperties.Provider.AWD_CLOUD && consentMissing(userId)
                && PlatformAiUserScope.call(userId, () -> platformModelCatalog == null || platformModelCatalog.mainlandInsteadOf(null) == null);
    }

    /**
     * 平台通道密钥由官网 provision，取不到时**不能**静默回退 BYOK：
     * 那会把用户自己的 key 花掉，也会掩盖「未分配额度」这类需要用户去官网处理的状态。
     * 这里原样抛出 AccountException（中文文案）。
     *
     * <p>server 模式多租户下密钥是 per-user 的，身份取自 {@link PlatformAiUserScope}；
     * 缺身份同样抛业务错误，**绝不回落机器级 key**（那等于拿别人的额度花钱）。
     */
    private PlatformAiKeyService.Resolved platformConnection(String modelId) {
        Long userId = PlatformAiUserScope.current();
        // 跨境同意闸（问题 130）：撤回后平台通道当场停用，首启默认成平台通道也绕不过去。
        // 机器级账户看本机那份同意，用自己密钥的云端用户看他自己那份（dev-board#2650）。
        Runnable consent = consentGate(modelId);
        if (consent != null) consent.run();
        // 余额闸排在取 key 之前：本地已经缓存过 key 时 apiKey() 根本不联网，
        // 「没充值就不能用」不能只靠取 key 那一刻的 409（见 PlatformCreditsGate）
        platformCreditsGate.ensureCredits(userId);
        // 试用计量：标记本轮真的走了云端平台通道（纯本地/BYOK 回合不计次，规格 §1.4）
        com.checkba.service.trial.TrialTurnScope.markPlatformUse();
        PlatformAiKeyService.Resolved connection = platformAiChannel.connection();
        // 请求发出前先把用量基线建起来，否则重启后第一条消息只够建基线、cost 永远留空
        usageAccountant.ensureBaselineAsync(userId);
        return connection;
    }

    /**
     * 断开账户后把 activeProvider 从平台通道摘下来，返回切换到的供应商（本来就不是平台通道时返回 null）。
     *
     * 不做这一步的话：platformAiChannel 不可用 → 每条消息都在 {@link #platformConnection} 抛
     * NOT_CONNECTED，而设置页仍把「本产品 云端」渲染成正常选中（不可选标记刻意豁免当前选项），
     * 用户看不出问题出在哪。落点按「哪个还能用」挑，避免一律摔回本地 Ollama（多数人没装）。
     */
    public String demotePlatformProvider() {
        String active = systemSettingService.get("ai.activeProvider", null);
        if (active == null
                || !AiModelProperties.Provider.AWD_CLOUD.name().equalsIgnoreCase(active.trim())) {
            return null;
        }
        // server 模式多租户：ai.activeProvider 是全局设置，而平台通道的密钥是 per-user 的。
        // 管理员断开机器级账户不该把还在正常用 per-user 密钥的租户一起打断。
        if (platformAiChannel.hasPerUserKeys()) {
            log.info("机器级账户已断开，但仍有按用户的平台通道密钥在用，保持 AWD_CLOUD 不降级");
            return null;
        }
        // GEMINI 档下线后落点只剩两个：配了 key 就用 BYOK 的 OpenRouter，否则本地 Ollama
        String next;
        if (hasSetting(SETTING_OPENROUTER_API_KEY, aiModelProperties.getOpenRouter().getApiKey())) {
            next = AiModelProperties.Provider.OPENROUTER.name();
        } else {
            next = AiModelProperties.Provider.OLLAMA.name();
        }
        systemSettingService.set("ai.activeProvider", next);
        clearCache();
        log.info("账户已断开，AI 供应商由平台通道切换为 {}", next);
        return next;
    }

    private boolean hasSetting(String key, String staticFallback) {
        String value = getSetting(key, staticFallback);
        return value != null && !value.isBlank();
    }

    /**
     * Q24：国内站平台通道（awdai_）在轮次作用域里时带 {@code X-AWD-Turn}；其余（BYOK、国际、轮次外）为空。
     */
    static java.util.Map<String, String> turnHeaders(String apiKey) {
        String tag = PlatformTurnScope.current();
        if (tag == null || !tag.matches("^[0-9a-f]{32}$")) return java.util.Map.of();
        if (apiKey == null || !apiKey.startsWith("awdai_")) return java.util.Map.of();
        return java.util.Map.of("X-AWD-Turn", tag);
    }

    /** {@link #turnHeaders} and, on a server, {@link #callCountries}: the extra headers of one non-streamed platform call. */
    private java.util.Map<String, String> platformHeaders(String apiKey, String modelId) {
        java.util.function.Supplier<String> countries = callCountries(apiKey, modelId);
        String named = countries == null ? null : countries.get();
        if (named == null) return turnHeaders(apiKey);
        java.util.Map<String, String> headers = new java.util.HashMap<>(turnHeaders(apiKey));
        headers.put(com.checkba.service.account.AccountService.PERSON_COUNTRY_HEADER, named);
        return headers;
    }

    /**
     * A closed-weight model through the website gateway (awdai_, firm accounts): the countries of the people behind the call, read
     * again for every send; the gateway sees only this server. Null for everything else, so nothing of it ever goes to OpenRouter.
     */
    private java.util.function.Supplier<String> callCountries(String apiKey, String modelId) {
        if (apiKey == null || !apiKey.startsWith("awdai_") || !AiRegionPolicy.isClosedWeight(modelId)) return null;
        Long userId = PlatformAiUserScope.current();
        Long asker = PlatformAiUserScope.asker();
        return () -> PlatformAiUserScope.callAskedBy(asker, () -> PlatformAiUserScope.call(userId, () -> regionPolicy().personCountriesForCall()));
    }

    /** Cached closed-weight models remember who is asking (region check), so a client's instance is not the lawyer's. */
    private static String askerKey(String modelId) {
        Long asker = PlatformAiUserScope.asker();
        return asker == null || !AiRegionPolicy.isClosedWeight(modelId) ? "" : ":asker=" + asker;
    }

    /**
     * Q24：国际平台通道（非 awdai_）的非流式模型挂上生成 id 记录器（{@link TurnGenerations#nonStreamed}），
     * 国内站靠请求头记账，不挂。
     */
    static java.util.List<dev.langchain4j.model.chat.listener.ChatModelListener> turnListeners(String apiKey) {
        return apiKey != null && !apiKey.startsWith("awdai_")
                ? java.util.List.of(TurnGenerations.nonStreamed(apiKey)) : java.util.List.of();
    }

    /** 缓存 key 带密钥指纹：官网撤销重发后指纹变化，旧实例自然作废。 */
    private ChatLanguageModel getOrCreatePlatformModel(String modelId) {
        recordModelUse("AWD_CLOUD", modelId, false);
        PlatformAiKeyService.Resolved connection = platformConnection(modelId);
        String apiKey = connection.apiKey();
        String baseUrl = platformBaseUrl(connection);
        String cacheKey = "awd_cloud:" + baseUrl + ":" + connection.fingerprint() + ":" + modelId + askerKey(modelId);
        java.util.Map<String, String> headers = platformHeaders(apiKey, modelId);
        if (zdrRoutingFor(modelId, !connection.bailian()) != null) {
            // awdai_ / 百炼返回 null：computeIfAbsent 不存，落到下面照旧
            ChatLanguageModel routed = modelCache.computeIfAbsent(cacheKey, k -> privacyRoutedChatModel(apiKey, baseUrl,
                    modelId, aiModelProperties.getOpenRouter().getTimeout(), null, connection.bailian(), true));
            if (routed != null) return routed;
        }
        boolean gateway = connection.bailian() || isWebsiteGatewayKey(apiKey);
        if (!headers.isEmpty()) {
            // Q24：轮次里的辅助调用要带本轮计费标记（闭源模型另带所在国家）；缓存实例的请求头是固定的，所以这里单独建一个
            AiModelProperties.OpenRouter config = aiModelProperties.getOpenRouter();
            ChatLanguageModel blocking = blockingChatModel(apiKey, baseUrl, modelId, config.getTimeout(), null,
                    headers, turnListeners(apiKey), gateway);
            return DsmlSafeChatModel.gated(DsmlSafeChatModel.of(blocking, modelId), sendGate(modelId));
        }
        return modelCache.computeIfAbsent(cacheKey, k -> {
            log.info("Creating new AWD Cloud ChatModel instance for: {}", modelId);
            AiModelProperties.OpenRouter config = aiModelProperties.getOpenRouter();
            // 国内只走可信本站网关；国际只走配置中的 OpenRouter 地址。
            // BYOK 的用户自定义地址永远不能接收平台凭据。
            // logRequests 必须为 false，理由见 streamingModel 的 javadoc（请求体物化）
            ChatLanguageModel blocking = blockingChatModel(apiKey, baseUrl, modelId, config.getTimeout(), null,
                    java.util.Map.of(), turnListeners(apiKey), gateway);
            return DsmlSafeChatModel.gated(DsmlSafeChatModel.of(blocking, modelId), sendGate(modelId));
        });
    }

    /**
     * 两个流式通道（平台通道 / OpenRouter BYOK）共用的构建口径：自有的
     * {@link OpenRouterStreamingChatModel}，不再是 langchain4j 0.36 的 OpenAiStreamingChatModel。
     * 换实现的原因（思考增量被 openai4j 的 Delta 丢掉、保活注释被吞）写在那个类的 javadoc 里，
     * dev-board#364。
     *
     * <p>历史地雷备忘（仍适用于下面两个<b>非流式</b> {@code OpenAiChatModel}）：
     * <b>logRequests 必须为 false</b>（2026-08-29，随图片多模态一起改的）——openai4j 0.23 的
     * {@code RequestLoggingInterceptor.logDebug} 在把参数交给 {@code Logger.debug} <b>之前</b>
     * 先执行 {@code getBody(request)}（字节码实证），且这个版本不截断 base64。日志级别停在 INFO
     * 一行都不打印，却每次请求都把整个请求体物化成一个 String；一张 5MB 的图 base64 后约 6.7MB，
     * 一轮工具循环最多 30 轮。
     * 旧的流式通道还有一条 <b>logResponses 必须为 false</b> 的地雷（{@code StreamingRequestExecutor$2.onFailure}
     * 在 response==null 时先调 {@code ResponseLoggingInterceptor.log} 抛 NPE，errorHandler 永远走不到，
     * 传输层错误被整条吞掉只能等看门狗）——自有实现持有 HTTP 层后这条路径不存在了，
     * 但 {@code StreamingTransportFailureTest} 仍守着「连不上必须回调 onError」这条契约。
     */
    static dev.langchain4j.model.chat.StreamingChatLanguageModel
            streamingModel(String apiKey, String baseUrl, String modelId, java.time.Duration timeout) {
        return new OpenRouterStreamingChatModel(apiKey, baseUrl, modelId, timeout);
    }

    /**
     * 带并发上限的构建口径（dev-board#812 K32 ⑤）。
     *
     * <p>OkHttp 的 Dispatcher 挂在 client 上，而 client 被本工厂按 (模型 id, key) 缓存复用，
     * 所以这个值必须在构建时给定——换句话说，改 {@code ai.model.open-router.max-requests-per-host}
     * 之后要 {@code clearCache()} 才生效，与既有的超时/密钥口径一致。
     */
    static dev.langchain4j.model.chat.StreamingChatLanguageModel
            streamingModel(String apiKey, String baseUrl, String modelId, java.time.Duration timeout,
                           int maxRequestsPerHost) {
        return new OpenRouterStreamingChatModel(apiKey, baseUrl, modelId, timeout, maxRequestsPerHost);
    }

    /**
     * 带思考强度与供应商路由的构建口径（dev-board#1061）；两者都为 null 时与五参版本完全一致。
     */
    static dev.langchain4j.model.chat.StreamingChatLanguageModel
            streamingModel(String apiKey, String baseUrl, String modelId, java.time.Duration timeout,
                           int maxRequestsPerHost, String reasoningEffort,
                           OpenRouterStreamingChatModel.ProviderRouting providerRouting) {
        return new OpenRouterStreamingChatModel(apiKey, baseUrl, modelId, timeout, maxRequestsPerHost,
                reasoningEffort, providerRouting);
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.config.AiProviderRoutingProperties providerRoutingProperties;

    /** 首字节前只收到保活多少秒后换一家供应商重发一次（0 = 不重发）。 */
    @org.springframework.beans.factory.annotation.Value("${ai.first-byte-requeue-seconds:30}")
    private int firstByteRequeueSeconds = 30;

    /**
     * 零留存是对用户的数据承诺，配错不能静默失效：zdr-models / preferred-providers 里写错的模型 id
     * （拼写、yml 键漏了 {@code "[...]"}、日期变体）只会让那个模型悄悄不带过滤。启动时逐条核对目录，对不上打 ERROR。
     */
    @jakarta.annotation.PostConstruct
    void checkPrivacyRoutingConfig() {
        checkPrivacyRoutingConfig(providerRoutingProperties, shippedApplicationYaml());
    }

    /**
     * 随包 application*.yml 里写着的 id 配错（目录改名而名单没跟上）：打 ERROR、照常启动——随包名单有
     * {@code shippedConfigForcesZdrOnElevenModelsAndOnlyPrefersWaferForTheTwoKimi} 逐个目录 id 守着，桌面端起不来比漏一个模型更糟。
     * 环境变量 / 外部 yml 覆盖里写了目录外的 id：启动失败（lead 2026-12-12，#2274 复审 N-c）。
     */
    static void checkPrivacyRoutingConfig(com.checkba.config.AiProviderRoutingProperties r, String shippedYaml) {
        for (String problem : privacyRoutingConfigProblems(r)) {
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("'([^']*)'").matcher(problem);
            String id = m.find() ? m.group(1).replace("[", "").replace("]", "").trim() : "";
            // dev-board#2280：零留存辅助模型配错没有「随包只告警」的豁免——它的 id（如 qwen3.7-flash）在随包 yml 别处也出现，
            // 豁免会让一个外部覆盖把零留存会话的辅助调用悄悄送到不带过滤的模型上
            if (!problem.startsWith("zdr-helper-model") && !id.isEmpty() && shippedYaml != null && java.util.regex.Pattern.compile(
                    "(?m)(^|[\\s\"'\\[-])" + java.util.regex.Pattern.quote(id) + "($|[\\s\"'\\]:,])").matcher(shippedYaml).find()) {
                log.error("ai.provider-routing misconfigured: {}", problem);
            } else {
                throw new IllegalStateException("ai.provider-routing override misconfigured: " + problem);
            }
        }
    }

    private static String shippedApplicationYaml() {
        StringBuilder all = new StringBuilder();
        try {
            for (org.springframework.core.io.Resource res : new org.springframework.core.io.support.PathMatchingResourcePatternResolver()
                    .getResources("classpath*:application*.yml")) {
                all.append(res.getContentAsString(java.nio.charset.StandardCharsets.UTF_8)).append('\n');
            }
        } catch (java.io.IOException e) {
            log.warn("Cannot read the shipped application yml for the provider-routing check: {}", e.getMessage());
        }
        return all.toString();
    }

    static java.util.List<String> privacyRoutingConfigProblems(com.checkba.config.AiProviderRoutingProperties r) {
        java.util.List<String> problems = new java.util.ArrayList<>();
        if (r == null) return problems;
        for (String id : r.getZdrModels() == null ? java.util.List.<String>of() : r.getZdrModels()) {
            if (id == null || AllowedModels.fromId(id.trim()) == null)
                problems.add("zdr-models entry '" + id + "' is not a catalogue model id; that model gets no zero-retention filter");
        }
        boolean anyZdr = r.getZdrModels() != null && r.getZdrModels().stream().anyMatch(m -> m != null && !m.isBlank());
        String helper = r.getZdrHelperModel();
        if (anyZdr && (helper == null || helper.isBlank()))
            problems.add("zdr-helper-model '' is not set; helper calls for zero-retention conversations would leave the filter");
        else if (helper != null && !helper.isBlank() && !r.zdr(helper.trim()))
            problems.add("zdr-helper-model '" + helper.trim() + "' is not on zdr-models; helper calls would carry no zero-retention filter");
        if (r.getPreferredProviders() != null) {
            r.getPreferredProviders().forEach((id, providers) -> {
                if (id == null || AllowedModels.fromId(id.trim()) == null)
                    problems.add("preferred-providers key '" + id + "' is not a catalogue model id (write it as \"[vendor/model]\")");
                if (providers == null || providers.stream().noneMatch(p -> p != null && !p.isBlank()))
                    problems.add("preferred-providers entry '" + id + "' has no provider");
            });
        }
        return problems;
    }

    void setProviderRoutingForTest(com.checkba.config.AiProviderRoutingProperties p, int requeueSeconds) {
        this.providerRoutingProperties = p;
        this.firstByteRequeueSeconds = requeueSeconds;
    }

    /**
     * 该模型的供应商路由偏好；排序/量化/换家只对思考型模型名单生效。零留存（{@code zdr-models}）逐模型生效，
     * 与开关和名单无关：名单外的 ZDR 模型只带 {@code provider.zdr=true}；{@code preferred-providers} 同理只带
     * {@code provider.order}（优先、不保证）。都不适用时返回 null。
     */
    OpenRouterStreamingChatModel.ProviderRouting providerRoutingFor(String modelId) {
        return providerRoutingFor(modelId, intlPlatform());
    }

    /** @param intl the request goes over the international platform channel (adds the intl policy) */
    OpenRouterStreamingChatModel.ProviderRouting providerRoutingFor(String modelId, boolean intl) {
        OpenRouterStreamingChatModel.ProviderRouting base = baseProviderRoutingFor(modelId);
        return intl ? intlRouting(modelId, base) : base;
    }

    private OpenRouterStreamingChatModel.ProviderRouting baseProviderRoutingFor(String modelId) {
        com.checkba.config.AiProviderRoutingProperties r = providerRoutingProperties;
        com.checkba.config.AiReasoningProperties reasoning = reasoningProperties;
        if (r == null) return null;
        boolean zdr = r.zdr(modelId);
        java.util.List<String> order = r.preferredProviders(modelId);
        if (!r.isEnabled() || reasoning == null || !reasoning.listed(modelId)) {
            return OpenRouterStreamingChatModel.ProviderRouting.privacyOnly(zdr, order);
        }
        return new OpenRouterStreamingChatModel.ProviderRouting(r.getSort(),
                r.getQuantizations() == null ? java.util.List.of() : java.util.List.copyOf(r.getQuantizations()),
                r.isAllowFallbacks(), Math.max(0, firstByteRequeueSeconds), zdr, order);
    }

    /**
     * 思考强度配置（dev-board#1061）。字段注入而不进构造器：本类由 {@code @RequiredArgsConstructor}
     * 生成构造器，测试里有手工 new 的实例，缺它时一律不注入（= 改动前行为）。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.config.AiReasoningProperties reasoningProperties;

    void setReasoningPropertiesForTest(com.checkba.config.AiReasoningProperties p) { this.reasoningProperties = p; }

    /** 该模型本轮要带的思考强度；null = 不带（名单外/未配置）。 */
    String reasoningEffortFor(String modelId) {
        return reasoningEffortFor(modelId, null);
    }

    /**
     * 该模型本轮要带的思考强度（支持智能路由按轮覆盖）；仅对 {@link com.checkba.config.AiReasoningProperties#listed(String)}
     * 名单内的思考型模型生效，名单外或未配置时恒返回 null。
     */
    String reasoningEffortFor(String modelId, String effortOverride) {
        com.checkba.config.AiReasoningProperties p = reasoningProperties;
        if (p == null || !p.listed(modelId)) {
            return null;
        }
        if (effortOverride != null && !effortOverride.isBlank()) {
            return effortOverride.trim().toLowerCase(java.util.Locale.ROOT);
        }
        return p.effortFor(modelId);
    }

    /**
     * 能给这个模型选的思考强度；空 = 这条通道或这个模型带不上档位，界面上就不出现。
     * 只问能不能带，不算一次使用：不走 {@link #platformConnection}（那里会计次、查余额）。
     */
    public List<String> reasoningEfforts(String modelId) {
        ResolvedTarget target = resolveTarget(modelId, false);
        if (target.channel() == AiModelProperties.Provider.OWN_ACCOUNT) {
            return ownAiRouting.reasoningEfforts(target.modelId());
        }
        if (reasoningEffortFor(target.modelId()) == null) return List.of();
        boolean carried = switch (target.channel()) {
            case OPENROUTER -> !gatewayKey(resolveOpenRouterApiKey());
            case AWD_CLOUD -> !platformAiChannel.isBailian() && !gatewayKey(platformAiChannel.connection().apiKey());
            default -> false;
        };
        return carried ? List.of("low", "medium", "high") : List.of();
    }

    /** 官网网关的钥匙：{@link OpenRouterStreamingChatModel} 对它一律不带思考强度。 */
    private static boolean gatewayKey(String apiKey) {
        return apiKey != null && apiKey.startsWith("awdai_");
    }

    /**
     * Output cap for intl platform requests that set none (the agent turn, background calls). Without one, OpenRouter
     * reserves its fixed per-request cap (131072 for DeepSeek V4) against the balance up front: Kimi K3 ($16/M output)
     * reserves about $2.10 per round, so a wallet under that cannot chat at all (0.95.1, winpc QA). 32768 leaves room
     * for the longest single replies the product asks for (a streamed document body of ~20k Chinese characters plus
     * medium reasoning); a reply that does reach it ends with finish_reason=length, which the orchestrator already
     * turns into a "continue" pause. cn (Bailian) and own-key channels are unchanged.
     */
    static final int INTL_PLATFORM_OUTPUT_CAP = 32768;

    private dev.langchain4j.model.chat.StreamingChatLanguageModel getOrCreatePlatformStreamingModel(
            String modelId, String reasoningEffortOverride) {
        recordModelUse("AWD_CLOUD", modelId, true);
        PlatformAiKeyService.Resolved connection = platformConnection(modelId);
        String apiKey = connection.apiKey();
        String effort = connection.bailian() ? null : reasoningEffortFor(modelId, reasoningEffortOverride);
        String baseUrl = platformBaseUrl(connection);
        String cacheKey = "awd_cloud_stream:" + baseUrl + ":" + connection.fingerprint() + ":" + modelId
                + (effort != null ? ":" + effort : "") + askerKey(modelId);
        return streamingModelCache.computeIfAbsent(cacheKey, k -> {
            log.info("Creating new AWD Cloud StreamingChatModel for: {} (effort={})", modelId, effort);
            AiModelProperties.OpenRouter config = aiModelProperties.getOpenRouter();
            var model = streamingModel(apiKey, baseUrl, modelId, config.getTimeout(),
                    config.getMaxRequestsPerHost(), effort, connection.bailian() ? null : forEndpoint(baseUrl, providerRoutingFor(modelId, true)));
            if (model instanceof OpenRouterStreamingChatModel or) {
                or.withBeforeSend(sendGate(modelId)).withPersonCountries(callCountries(apiKey, modelId));
                if (connection.bailian()) or.withWebsiteGateway();
                atStandardPrice(or, baseUrl, !connection.bailian());
            }
            return !connection.bailian() && model instanceof OpenRouterStreamingChatModel or
                    ? or.withDefaultOutputCap(INTL_PLATFORM_OUTPUT_CAP).withPlatformChannel() : model;
        });
    }

    private ChatLanguageModel getOrCreateOllamaModel(String modelName) {
        recordModelUse("OLLAMA", modelName, false);
        String baseUrl = resolveOllamaBaseUrl();
        String cacheKey = "ollama:" + baseUrl + "|" + modelName;
        return modelCache.computeIfAbsent(cacheKey, k -> {
            log.info("Creating new Ollama ChatModel instance for: {}", modelName);
            AiModelProperties.Ollama config = aiModelProperties.getOllama();
            return DsmlSafeChatModel.of(OllamaChatModel.builder()
                    .baseUrl(baseUrl)
                    .modelName(modelName) // use param or config? use param to support multiple local models if needed
                    .temperature(config.getTemperature())
                    .timeout(config.getTimeout())
                    .build(), modelName);
        });
    }

    // Streaming Cache
    private final Map<String, dev.langchain4j.model.chat.StreamingChatLanguageModel> streamingModelCache = boundedCache();

    public dev.langchain4j.model.chat.StreamingChatLanguageModel getStreamingChatModel(String modelId) {
        return getStreamingChatModel(modelId, null);
    }

    public dev.langchain4j.model.chat.StreamingChatLanguageModel getStreamingChatModel(
            String modelId, String reasoningEffortOverride) {
        // 判定顺序与 getChatModel 共用同一份实现（resolveTarget），不许在这里再抄一遍：
        // 两份会漂移，而漂移的表现是「同步路和流式路发给不同的模型」。
        // OLLAMA 档的流式实现没有三参 generate，AGENT/PLAN 模式会在编排层抛异常。
        ResolvedTarget target = resolveTarget(modelId, true);
        return switch (target.channel()) {
            case AWD_CLOUD -> getOrCreatePlatformStreamingModel(target.modelId(), reasoningEffortOverride);
            case OLLAMA -> getOrCreateOllamaStreamingModel(target.modelId());
            case MOCK -> MockChatModel.INSTANCE;
            // built per call and never cached: the key may be replaced or removed at any time
            case OWN_ACCOUNT -> {
                recordModelUse(target.channel().name(), target.modelId(), true);
                yield ownAiRouting.streaming(target.modelId(), null, reasoningEffortOverride);
            }
            case OPENROUTER -> getOrCreateOpenRouterStreamingModel(target.modelId(), reasoningEffortOverride);
        };
    }

    private dev.langchain4j.model.chat.StreamingChatLanguageModel getOrCreateOpenRouterStreamingModel(
            String modelId, String reasoningEffortOverride) {
        recordModelUse("OPENROUTER", modelId, true);
        String effort = reasoningEffortFor(modelId, reasoningEffortOverride);
        String cacheKey = "openrouter_stream:" + modelId + (effort != null ? ":" + effort : "");
        return streamingModelCache.computeIfAbsent(cacheKey, k -> {
            log.info("Creating new OpenRouter StreamingChatModel for: {} (effort={})", modelId, effort);
            AiModelProperties.OpenRouter config = aiModelProperties.getOpenRouter();
            
            String apiKey = resolveOpenRouterApiKey();
            String baseUrl = resolveOpenRouterBaseUrl();
            requireByokKey(apiKey);
            
            return streamingModel(apiKey, baseUrl, modelId, config.getTimeout(),
                    config.getMaxRequestsPerHost(), effort, forEndpoint(baseUrl, providerRoutingFor(modelId, false)));
        });
    }

    /**
     * BYOK 通道的 key 为空时当场拒绝，不许把 {@code Authorization: Bearer } 发出去。
     *
     * <p>非流式那条路早就有这道闸（openai4j 的 {@code OpenAiClient.Builder.openAiApiKey}
     * 直接抛「openAiApiKey cannot be null or empty」），而流式通道是我们自己持有 HTTP 层的
     * {@link OpenRouterStreamingChatModel}，空 key 会原样发出去，换回 OpenRouter 的
     * {@code {"error":{"message":"Missing Authentication header","code":401}}}——
     * 一条指不出任何下一步的上游 401。2026-09-16 国际站云后端就是这么坏的：
     * {@code ai.activeProvider} 没写进 system_setting，静态默认值 {@code open-router} 生效，
     * 而云后端本就不该有 BYOK key，于是每条消息都发空 Bearer。
     *
     * <p>文案红线同 AccountService：不得含「登录」「未授权」「请先」三个子串，
     * 否则前端 api.js 会按 4010 掉线处理、把真正的原因连同会话一起清掉。
     */
    private static void requireByokKey(String apiKey) {
        if (apiKey == null || apiKey.isBlank()) {
            // 设置页没有填 Key、换供应商的地方（dev-board#2785），与 modelNotConfigured 提示同一口径：指向环境变量
            throw new ModelNotConfiguredException(com.checkba.service.LangText.of(
                    "当前 AI 供应商是「自备 Key」（OpenRouter），但没有配置 API Key。"
                            + "请服务器管理员设置环境变量 OPENROUTER_API_KEY 并重启后端服务",
                    "The AI provider is your own key (OpenRouter), but no API Key is configured. "
                            + "Ask the server administrator to set the OPENROUTER_API_KEY environment variable "
                            + "and restart the backend"));
        }
    }

    /**
     * 这台后端根本没有可用的模型（自建服务器首次启动、没配 Key，dev-board#2611）。
     * 与上游瞬时故障分开：重试不会好，{@link AiFailureNotices} 据此给「还没配置模型、去哪里配」那一句。
     * 仍是 {@link IllegalStateException}，既有调用方与断言不受影响。
     */
    public static final class ModelNotConfiguredException extends IllegalStateException {
        public ModelNotConfiguredException(String message) {
            super(message);
        }
    }

    private dev.langchain4j.model.chat.StreamingChatLanguageModel getOrCreateOllamaStreamingModel(String modelName) {
        recordModelUse("OLLAMA", modelName, true);
        String baseUrl = resolveOllamaBaseUrl();
        String cacheKey = "ollama_stream:" + baseUrl + "|" + modelName;
        return streamingModelCache.computeIfAbsent(cacheKey, k -> {
            log.info("Creating new Ollama StreamingChatModel for: {}", modelName);
            AiModelProperties.Ollama config = aiModelProperties.getOllama();
            return dev.langchain4j.model.ollama.OllamaStreamingChatModel.builder()
                    .baseUrl(baseUrl)
                    .modelName(modelName)
                    .temperature(config.getTemperature())
                    .timeout(config.getTimeout())
                    .build();
        });
    }
}
