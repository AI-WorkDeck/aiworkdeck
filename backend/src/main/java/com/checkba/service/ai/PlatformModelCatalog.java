// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import com.checkba.service.LangText;
import com.checkba.service.account.AccountException;
import com.checkba.service.account.AccountTransport;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/** Provider catalogue scoped to the actual platform credential and trusted endpoint. */
@Service
@Slf4j
public class PlatformModelCatalog {

    /** 所选模型已不在可选范围时 AccountException 的 reason。 */
    public static final String MODEL_UNAVAILABLE_REASON = "model_unavailable";
    private final PlatformAiChannel channel;
    private final AccountTransport transport;
    private final String openRouterBase;
    private final ObjectMapper mapper = new ObjectMapper();
    private final Map<String, Snapshot> cache = new ConcurrentHashMap<>();
    long retryDelayMs = 500;
    java.util.function.LongSupplier clock = System::currentTimeMillis;
    /** @param stale kept because a refresh failed: good enough to run on, not to decide that a model is gone */
    private record Snapshot(long expiresAt, Catalog catalog, boolean stale) {}
    /**
     * @param note hint key from the gateway (e.g. long_files); the clients hold the wording and skip keys they do not know
     * @param priceKnown false: the model has no approved-host list. The two prices are then only OpenRouter's list price, often
     *                   that of a host we do not use: show it marked as a reference price; a spending limit must not trust it alone.
     */
    public record Model(String id, String name, String vendor, int contextLength, int maxOutputTokens,
                        boolean supportsTools, boolean supportsVision, double inputPricePerMillion,
                        double outputPricePerMillion, boolean tiered, String note, boolean priceKnown) {
        public Model(String id, String name, String vendor, int contextLength, int maxOutputTokens, boolean supportsTools,
                     boolean supportsVision, double inputPricePerMillion, double outputPricePerMillion, boolean tiered) {
            this(id, name, vendor, contextLength, maxOutputTokens, supportsTools, supportsVision,
                    inputPricePerMillion, outputPricePerMillion, tiered, null, true);
        }
        public Model(String id, String name, String vendor, int contextLength, int maxOutputTokens, boolean supportsTools,
                     boolean supportsVision, double inputPricePerMillion, double outputPricePerMillion, boolean tiered, String note) {
            this(id, name, vendor, contextLength, maxOutputTokens, supportsTools, supportsVision,
                    inputPricePerMillion, outputPricePerMillion, tiered, note, true);
        }
        public Model(String id, String name, String vendor, int contextLength, int maxOutputTokens, boolean supportsTools,
                     boolean supportsVision, double inputPricePerMillion, double outputPricePerMillion, boolean tiered, boolean priceKnown) {
            this(id, name, vendor, contextLength, maxOutputTokens, supportsTools, supportsVision,
                    inputPricePerMillion, outputPricePerMillion, tiered, null, priceKnown);
        }
    }
    /**
     * @param regionHidden closed-weight models left out for region reasons (item 302), drives the picker notice
     * @param mainlandModels models the website lists as confirmed to stay in mainland China (dev-board#2650), also those
     *                       outside the menu; everything else, and everything on an older website, may leave
     * @param helperModels   China site: not in the menu, but served when called by name (sorting of captures, review of
     *                       automatic writing, dictation); empty on an older website
     * @param unreadable   gateway rows we had to drop: their ids, "" for a row without one (dev-board#2817)
     * @param mainModel    international firm gateway: the model the website offers for what a person asks, null if none.
     *                     Only {@link #mainModel(Catalog)} may use it, after our own region check (dev-board#2989)
     */
    public record Catalog(String provider, String currency, String defaultModel,
                          double marginMultiplier, List<Model> models, int regionHidden, Set<String> mainlandModels, List<Model> helperModels,
                          Set<String> unreadable, String mainModel) {
        public Catalog(String provider, String currency, String defaultModel, double marginMultiplier, List<Model> models, int regionHidden, Set<String> mainlandModels) {
            this(provider, currency, defaultModel, marginMultiplier, models, regionHidden, mainlandModels, List.of(), Set.of(), null);
        }
        public Catalog(String provider, String currency, String defaultModel, double marginMultiplier, List<Model> models, int regionHidden) {
            this(provider, currency, defaultModel, marginMultiplier, models, regionHidden, Set.of());
        }
        public Catalog(String provider, String currency, String defaultModel, double marginMultiplier, List<Model> models) {
            this(provider, currency, defaultModel, marginMultiplier, models, 0, Set.of());
        }
    }

    /** International channel policy (platform.intl). Field-injected: tests build this class by hand. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.config.PlatformIntlProperties intlProperties;

    void setIntlPropertiesForTest(com.checkba.config.PlatformIntlProperties p) { this.intlProperties = p; }

    /** Closed-weight region rule (item 302). Field-injected; null = the shipped lists with no observed region. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private AiRegionPolicy regionPolicy;

    void setRegionPolicyForTest(AiRegionPolicy p) { this.regionPolicy = p; }

    /** The website's list of offered models. Field-injected; null = only {@code platform.intl.unserved-models} is left out. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private PlatformOfferedModels offeredModels;

    void setOfferedModelsForTest(PlatformOfferedModels m) { this.offeredModels = m; }

    /** International platform channel: no host we may use serves this model. Models stay in {@link #current()}: internal calls name them. */
    private boolean unserved(Catalog catalog, String id) {
        if (!"openrouter".equals(catalog.provider())) return false;
        if (intl().isUnserved(id)) return true;
        PlatformOfferedModels.Offer offer = offered(catalog);
        return offer != null && offer.lacks(id);
    }

    /**
     * What the website's list leaves of this catalogue; null where no list applies. A list without any usable model of the
     * catalogue would empty the menu, and ignoring it would offer every model again: the last usable list stays in use, and
     * without one only our built-in models are offered (dev-board#2286).
     */
    PlatformOfferedModels.Offer offered(Catalog catalog) {
        if (offeredModels == null || !"openrouter".equals(catalog.provider())) return null;
        List<String> usable = usable(catalog);
        if (usable.isEmpty()) return null;
        PlatformOfferedModels.Offer offer = offeredModels.forCatalogue(usable);
        if (offer == null || !offer.notes().isEmpty()) return offer;
        Map<String, String> builtIn = new LinkedHashMap<>();
        for (String id : Arrays.asList(intl().getDefaultModel(), intl().getFallbackModel(), intl().getMainModel(), intl().getDeepModel()))
            if (id != null && usable.contains(id.trim())) builtIn.put(AllowedModels.canonicalModelId(id), "");
        if (builtIn.isEmpty()) builtIn.put(AllowedModels.canonicalModelId(usable.get(0)), "");
        return new PlatformOfferedModels.Offer(builtIn);
    }

    private List<String> usable(Catalog catalog) {
        return catalog.models().stream().filter(Model::supportsTools).map(Model::id).filter(id -> !intl().isUnserved(id)).toList();
    }

    /** International platform channel: {@link #offered} leaves this model out. */
    boolean leavesOut(String id) { return unserved(current(), id); }

    /** The website's current list has a model of the catalogue. False also when the catalogue cannot be read. */
    boolean offeredListFits() {
        try { return offeredModels != null && offeredModels.fits(usable(current())); }
        catch (RuntimeException unavailable) { return false; }
    }

    /** International platform channel: the models that can answer a question, in the order of the website's list if there is one. */
    private List<Model> offeredToolModels(Catalog catalog, boolean vision) {
        PlatformOfferedModels.Offer offer = offered(catalog);
        List<Model> fit = catalog.models().stream().filter(Model::supportsTools).filter(m -> !vision || m.supportsVision())
                .filter(m -> !intl().isUnserved(m.id()) && (offer == null || !offer.lacks(m.id()))).toList();
        if (offer == null) return fit;
        Map<String, Integer> place = new HashMap<>();
        for (String id : offer.notes().keySet()) place.put(id, place.size());
        return fit.stream().sorted(Comparator.comparing((Model m) -> place.get(AllowedModels.canonicalModelId(m.id())))).toList();
    }

    /** The default is a model the website offers: the backup, else the first on its list, where ours is not. */
    private Catalog withOfferedDefault(Catalog catalog) {
        if (catalog == null || !unserved(catalog, catalog.defaultModel())) return catalog;
        List<Model> fit = offeredToolModels(catalog, false);
        if (fit.isEmpty()) return catalog;
        String id = firstToolModel(fit, intl().getFallbackModel()).orElse(fit.get(0).id());
        return new Catalog(catalog.provider(), catalog.currency(), id, catalog.marginMultiplier(), catalog.models(),
                catalog.regionHidden(), catalog.mainlandModels(), catalog.helperModels(), catalog.unreadable(), catalog.mainModel());
    }

    private AiRegionPolicy region() {
        AiRegionPolicy p = regionPolicy;
        if (p == null) regionPolicy = p = AiRegionPolicy.withDefaults();
        return p;
    }

    private com.checkba.config.PlatformIntlProperties intl() {
        return intlProperties != null ? intlProperties : com.checkba.config.PlatformIntlProperties.defaults();
    }

    public PlatformModelCatalog(PlatformAiChannel channel, AccountTransport transport,
            @Value("${ai.model.open-router.base-url:https://openrouter.ai/api/v1}") String openRouterBase) {
        this.channel = channel;
        this.transport = transport;
        this.openRouterBase = openRouterBase.replaceAll("/+$", "");
    }

    public Catalog current() { return withOfferedDefault(read()); }

    private Catalog read() {
        PlatformAiKeyService.Resolved connection = channel.connection();
        String key = key(connection);
        Snapshot previous = cache.get(key);
        if (previous != null && previous.expiresAt() > clock.getAsLong()) return previous.catalog();
        AccountTransport.Reply reply = fetch(connection);
        if (reply.status() == 401 || reply.status() == 403) {
            // key 已被吊销/重发：走现有的作废通知，再取一次 key 重拉
            channel.onKeyRejected(PlatformAiUserScope.current(), connection.fingerprint());
            connection = channel.connection();
            key = key(connection);
            previous = cache.get(key);
            reply = fetch(connection);
        }
        if (reply.networkFailure() || reply.status() != 200) {
            if (previous != null) {
                log.warn("Model catalogue refresh failed (status={}), serving stale snapshot", reply.status());
                // A failed refresh must not make every subsequent file repeat the same network wait.
                cache.replace(key, previous, new Snapshot(clock.getAsLong() + 30_000, previous.catalog(), true));
                return previous.catalog();
            }
            throw notReadable();
        }
        Catalog catalog;
        try { catalog = parse(reply.body(), connection.bailian(), connection.defaultModel()); }
        catch (Exception e) {
            if (previous != null) {
                log.warn("Model catalogue response unparseable, serving stale snapshot");
                // A failed refresh must not make every subsequent file repeat the same network wait.
                cache.replace(key, previous, new Snapshot(clock.getAsLong() + 30_000, previous.catalog(), true));
                return previous.catalog();
            }
            throw new AccountException(AccountException.Kind.MALFORMED,
                    LangText.of("模型目录数据不完整，请稍后重试", "The model catalogue is incomplete. Retry shortly"));
        }
        if (cache.size() >= 256) cache.clear();
        // a list made while the region answer changed belongs to neither
        if (key.equals(key(connection))) cache.put(key, new Snapshot(clock.getAsLong() + 60_000, catalog, false));
        return catalog;
    }

    private String base(PlatformAiKeyService.Resolved connection) {
        return connection.bailian() ? connection.baseUrl() : openRouterBase;
    }

    /**
     * Cache key of an account's catalogue: endpoint, on a server the countries it was asked for (gateway) or the region verdicts
     * it was filtered with (OpenRouter), and credential ({@link #known}).
     */
    private String key(PlatformAiKeyService.Resolved connection) {
        String region = connection.bailian() ? countries(connection) : region().verdictsForCall();
        return base(connection) + (region == null ? "" : ":" + region) + ":" + connection.fingerprint();
    }

    /** The website gateway lists models by region and sees only this server; null on a desktop and for OpenRouter. */
    private String countries(PlatformAiKeyService.Resolved connection) {
        return connection.bailian() ? region().personCountriesForCall() : null;
    }

    private AccountTransport.Reply send(PlatformAiKeyService.Resolved connection) {
        String url = base(connection) + "/models", countries = countries(connection);
        return countries == null ? transport.send("GET", url, connection.apiKey(), null)
                : transport.send("GET", url, connection.apiKey(), null,
                        Map.of(com.checkba.service.account.AccountService.PERSON_COUNTRY_HEADER, countries));
    }

    /** 拉一次目录；网络失败或非 200（401/403 除外，交给调用方换 key）时退避后重试一次。 */
    private AccountTransport.Reply fetch(PlatformAiKeyService.Resolved connection) {
        AccountTransport.Reply reply = send(connection);
        if (reply.status() == 200 || reply.status() == 401 || reply.status() == 403) return reply;
        log.warn("Model catalogue fetch failed (status={}), retrying once", reply.status());
        try { Thread.sleep(retryDelayMs); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); return reply; }
        reply = send(connection);
        if (reply.status() != 200) log.warn("Model catalogue retry failed (status={})", reply.status());
        return reply;
    }

    Catalog parse(String json, boolean bailian, String preferredDefault) throws Exception {
        Map<?, ?> body = mapper.readValue(json, Map.class);
        Object raw = body.get(bailian ? "models" : "data");
        if (!(raw instanceof List<?> items)) throw new IllegalArgumentException("models");
        List<Model> models = new ArrayList<>();
        int regionHidden = 0;
        Set<String> unreadable = new HashSet<>();
        for (Object item : items) {
            if (!(item instanceof Map<?, ?> row) || !(row.get("id") instanceof String id) || id.isBlank()) {
                unreadable.add("");
                continue;
            }
            String name = row.get("name") instanceof String value ? value : id;
            if (bailian) {
                Model model = bailianModel(row, id, name);
                if (model == null) unreadable.add(id);
                else models.add(model);
            } else {
                // closed-weight families: only where the region rule allows them (item 302); all switches off = none
                AiRegionPolicy.Verdict verdict = region().platform(id);
                if (verdict != AiRegionPolicy.Verdict.ALLOWED) {
                    if (verdict == AiRegionPolicy.Verdict.REGION) regionHidden++;
                    continue;
                }
                Map<?, ?> architecture = row.get("architecture") instanceof Map<?, ?> map ? map : Map.of();
                if (!(architecture.get("output_modalities") instanceof List<?> outputs) || !outputs.contains("text")) continue;
                Map<?, ?> price = row.get("pricing") instanceof Map<?, ?> map ? map : Map.of();
                boolean tools = row.get("supported_parameters") instanceof List<?> parameters && parameters.contains("tools");
                boolean vision = architecture.get("input_modalities") instanceof List<?> inputs && inputs.contains("image");
                AllowedModels.PriceTier approved = IntlPlatformPrices.tier(id, 0);
                // routers such as openrouter/auto are listed at -1: no price of their own, not a model to offer
                if (approved == null && (!validPrice(price.get("prompt")) || !validPrice(price.get("completion")))) continue;
                Map<?, ?> top = row.get("top_provider") instanceof Map<?, ?> map ? map : Map.of();
                models.add(new Model(id, name, id.contains("/") ? id.substring(0, id.indexOf('/')) : "OpenRouter",
                        integer(row.get("context_length")), integer(top.get("max_completion_tokens")), tools, vision,
                        approved != null ? approved.inputPricePerM() : number(price.get("prompt")) * 1_000_000,
                        approved != null ? approved.outputPricePerM() : number(price.get("completion")) * 1_000_000,
                        price.get("overrides") instanceof List<?> tiers && !tiers.isEmpty(), approved != null));
            }
        }
        if (models.isEmpty()) throw new IllegalArgumentException("empty catalogue");
        String preferred = body.get("defaultModel") instanceof String value ? value : preferredDefault;
        // 国际站（OpenRouter 全量目录）官网不下发默认模型：旧逻辑取「目录里第一个能调工具的」，
        // 那是 OpenRouter 的排序（2026-12-05 是一个被拒的 stealth 模型，用户先看到报错再回落）。
        // 没有指定时默认 Claude Sonnet 5.5（dev-board#1951）；目录里没有它才退回第一个能调工具的。
        // intl default DeepSeek V4 Pro, then the backup (Kimi K3) if V4 Pro is absent
        String fallback = bailian ? null : intl().getDefaultModel();
        String secondFallback = bailian ? null : intl().getFallbackModel();
        String defaultModel = firstToolModel(models, preferred)
                .or(() -> firstToolModel(models, fallback))
                .or(() -> firstToolModel(models, secondFallback))
                .orElseGet(() -> models.stream().filter(Model::supportsTools)
                        .map(Model::id).findFirst().orElse(models.get(0).id()));
        double margin = validPrice(body.get("marginMultiplier")) ? number(body.get("marginMultiplier")) : 1;
        String currency = body.get("currency") instanceof String c && !c.isBlank() ? c : (bailian ? "CNY" : "USD");
        Set<String> mainland = new LinkedHashSet<>();
        if (bailian && body.get("mainlandModels") instanceof List<?> ids)
            for (Object id : ids) if (id instanceof String s && !s.isBlank()) mainland.add(s);
        List<Model> helpers = new ArrayList<>();
        if (bailian && body.get("helperModels") instanceof List<?> rows)
            for (Object item : rows)
                if (item instanceof Map<?, ?> row && row.get("id") instanceof String id && !id.isBlank()) {
                    Model model = bailianModel(row, id, row.get("name") instanceof String n ? n : id);
                    if (model != null) helpers.add(model);
                }
        return new Catalog(bailian ? "bailian" : "openrouter", currency, defaultModel, margin, List.copyOf(models), regionHidden,
                Collections.unmodifiableSet(mainland), List.copyOf(helpers), Set.copyOf(unreadable),
                bailian && body.get("mainModel") instanceof String m && !m.isBlank() ? m : null);
    }

    private static Model bailianModel(Map<?, ?> row, String id, String name) {
        if (!validPrice(row.get("inputPricePerMillion")) || !validPrice(row.get("outputPricePerMillion"))) return null;
        return new Model(id, name, row.get("vendor") instanceof String value ? value : "Alibaba Cloud",
                integer(row.get("contextLength")), integer(row.get("maxOutputTokens")),
                Boolean.TRUE.equals(row.get("supportsTools")), Boolean.TRUE.equals(row.get("supportsVision")),
                number(row.get("inputPricePerMillion")), number(row.get("outputPricePerMillion")), Boolean.TRUE.equals(row.get("tiered")),
                row.get("note") instanceof String note ? note : null);
    }

    /** 国际站平台 AI 在官网未指定默认模型时的默认（开放权重 DeepSeek V4 Pro，配置见 platform.intl）。 */
    static final String INTERNATIONAL_DEFAULT_MODEL = AllowedModels.DEEPSEEK_V4_PRO.getModelId();

    private static java.util.Optional<String> firstToolModel(List<Model> models, String id) {
        if (id == null) return java.util.Optional.empty();
        return models.stream().filter(Model::supportsTools).filter(m -> m.id().equals(id)).map(Model::id).findFirst();
    }

    /** Confirmed to stay in mainland China. No label, no list or no catalogue all mean "may leave". */
    public boolean staysInMainland(String id) {
        try { return id != null && current().mainlandModels().contains(id); }
        catch (RuntimeException unavailable) { return false; }
    }

    /** The mainland model to use instead of {@code wanted}: the default if it qualifies, else the first that can do the same. Null = none. */
    public String mainlandInsteadOf(String wanted) { return mainlandInsteadOf(wanted, false); }

    /** @param needsVision the input has pictures: a model that cannot read them is no replacement */
    public String mainlandInsteadOf(String wanted, boolean needsVision) {
        return mainlandInsteadOf(current(), wanted, needsVision);
    }

    String mainlandInsteadOf(Catalog catalog, String wanted, boolean needsVision) {
        Model model = catalog.models().stream().filter(m -> m.id().equals(wanted)).findFirst().orElse(null);
        List<Model> fit = catalog.models().stream().filter(Model::supportsTools).filter(m -> catalog.mainlandModels().contains(m.id()))
                .sorted(Comparator.comparing((Model m) -> !m.id().equals(catalog.defaultModel()))).toList();
        return fit.stream().filter(m -> model == null || !model.supportsVision() || m.supportsVision()).findFirst()
                .or(() -> needsVision ? java.util.Optional.empty() : fit.stream().findFirst()).map(Model::id).orElse(null);
    }

    /** The international site's platform channel. No network call. */
    public boolean international() { return !channel.isBailian(); }

    public boolean contains(String id) { return current().models().stream().anyMatch(m -> m.id().equals(id)); }

    /** A model the app itself calls by name and the menu does not offer; null if the website does not serve it. Never for a choice the user makes. */
    public Model helper(String id) { return current().helperModels().stream().filter(m -> m.id().equals(id)).findFirst().orElse(null); }

    /**
     * The gateway's own list does not have this model, for certain ({@link #requireCertain()}). In doubt it throws like an
     * unreadable catalogue: a stored choice must not be lost. A doubtful list is still enough to say that a model is there.
     */
    boolean gatewayLacks(String id) {
        Catalog catalog = current();
        if (catalog.models().stream().anyMatch(m -> m.id().equals(id))) return false;
        requireCertain(catalog);
        return true;
    }

    /**
     * Throws like an unreadable catalogue unless the gateway's list is certain: it belongs to the account connected now (asked
     * again, the account may change during the fetch), was not kept after a failed refresh, and has no unreadable row.
     */
    void requireCertain() { requireCertain(current()); }

    private void requireCertain(Catalog catalog) {
        PlatformAiKeyService.Resolved connection = channel.connection();
        Snapshot own = cache.get(key(connection));
        if (!connection.bailian() || own == null || own.catalog() != catalog || own.stale()
                || !catalog.unreadable().isEmpty()) throw notReadable();
    }

    public Model model(String id) { return find(current(), id); }

    /** 当前账户的密钥最近读到的目录（过期的也算），不联网；没读过返回 null。看密钥不看站点：国际站的团队账户走百炼网关。 */
    Catalog known() {
        String key = ":" + channel.keyFingerprint();
        return withOfferedDefault(cache.entrySet().stream().filter(e -> e.getKey().endsWith(key)).map(Map.Entry::getValue)
                .max(java.util.Comparator.comparingLong(Snapshot::expiresAt)).map(Snapshot::catalog).orElse(null));
    }

    /**
     * 按这个编号实际会运行的模型的显示名，来自 {@link #known}；没见过返回 null。
     * {@link #resolveModel} 会悄悄换成默认模型的地区不提供的闭源模型，写默认模型的名字，两处要一起改；
     * 百炼网关（国内站、团队账户）没有的编号不换名字：交办不会换模型跑，会暂停（{@link ChatModelFactory#requireAssignmentModel}）。
     */
    String knownName(String requested) {
        Catalog catalog = known();
        if (catalog == null) return null;
        String id = AllowedModels.canonicalModelId(requested);
        boolean replaced = !"bailian".equals(catalog.provider()) && catalog.models().stream().noneMatch(m -> m.id().equals(id)) && !region().allowsPlatform(id);
        String runs = replaced ? catalog.defaultModel() : id;
        return catalog.models().stream().filter(m -> m.id().equals(runs)).map(Model::name).findFirst().orElse(null);
    }

    public String resolve(String requested) { return resolveModel(requested, false).id(); }

    /**
     * The model that answers what a person asks on the international platform ({@code platform.intl.main-model}), or null where
     * it may not: the China site, a region that does not allow it or is unknown, or not in the list. A firm account's gateway
     * names the model itself ({@code mainModel} in its list); without that field nothing changes. The region is checked
     * here again because the list may be older than the last region report.
     */
    Model mainModel(Catalog catalog) {
        String id = "openrouter".equals(catalog.provider()) ? intl().getMainModel() : catalog.mainModel();
        if (id == null || id.isBlank() || !region().allowsPlatform(id.trim()) || unserved(catalog, id.trim())) return null;
        Model main = find(catalog, id.trim());
        return main != null && main.supportsTools() ? main : null;
    }

    /**
     * The model that runs for this choice, id and name from one catalogue.
     *
     * @param assignmentRun a standing task's run: a model it names that the gateway's list does not have is a passing failure,
     *                      never another model. The guard ({@link ChatModelFactory#requireAssignmentModel}) let it through, so
     *                      the list changed since; the next run meets the guard.
     */
    Model resolveModel(String requested, boolean assignmentRun) {
        return resolveModel(current(), requested, assignmentRun);
    }

    Model resolveModel(Catalog catalog, String requested, boolean assignmentRun) {
        String id = AllowedModels.canonicalModelId(requested);
        Model listed = find(catalog, id);
        if (listed != null) return listed;
        boolean named = requested != null && !requested.isBlank() && !"default".equals(requested) && !SmartModelRouter.isAutoModel(requested);
        if (assignmentRun && named && "bailian".equals(catalog.provider())) throw notReadable();
        // an explicit or saved pick of a closed-weight model the region rule denies falls back to the intl default, silently
        if ("openrouter".equals(catalog.provider()) && !region().allowsPlatform(id)) {
            log.info("Model {} is not offered on the international platform, using {}", id, catalog.defaultModel());
            return find(catalog, catalog.defaultModel());
        }
        // Saved pre-migration OpenRouter choices cannot be sent to Bailian unchanged.
        if (!named || "bailian".equals(catalog.provider()) && AllowedModels.isAllowed(requested)) {
            return find(catalog, catalog.defaultModel());
        }
        throw unavailable();
    }

    private static Model find(Catalog catalog, String id) {
        return catalog.models().stream().filter(m -> m.id().equals(id)).findFirst().orElse(null);
    }

    private static AccountException notReadable() {
        return new AccountException(AccountException.Kind.NETWORK,
                LangText.of("模型目录暂时不可用，请稍后重试", "The model catalogue is temporarily unavailable. Retry shortly"));
    }

    static AccountException unavailable() {
        // reason 让后台交办认出「模型没了」（dev-board#2509）：暂停并在恢复时改用默认模型，而不是每次触发都照样失败
        return new AccountException(AccountException.Kind.CONFLICT,
                LangText.of("所选模型已不可用，请从模型列表重新选择", "The selected model is unavailable. Choose another model from the catalogue"),
                MODEL_UNAVAILABLE_REASON);
    }

    public SmartModelRouter.RouteDecision adapt(SmartModelRouter.RouteDecision route, boolean needsVision) {
        Catalog catalog = current();
        // intl: a model no approved host serves would only be refused
        List<Model> candidates = "openrouter".equals(catalog.provider()) ? offeredToolModels(catalog, needsVision)
                : catalog.models().stream().filter(Model::supportsTools).filter(m -> !needsVision || m.supportsVision()).toList();
        Model exact = candidates.stream().filter(m -> m.id().equals(route.effectiveModelId())).findFirst().orElse(null);
        if ("bailian".equals(catalog.provider()) && route.routed()) {
            String preferred = route.tier() == SmartModelRouter.Tier.DEEP ? "qwen3.8-max" : "qwen3.8-flash";
            Model main = mainModel(catalog);
            exact = main != null && (!needsVision || main.supportsVision()) ? main : catalog.models().stream().filter(Model::supportsTools)
                    .filter(m -> !needsVision || m.supportsVision())
                    .filter(m -> m.id().equals(preferred)).findFirst().orElse(exact);
        }
        if ("openrouter".equals(catalog.provider()) && route.routed()) {
            // Auto on intl = Claude Opus where the region allows it. Elsewhere DeepSeek V4 Pro, higher tier / images = Kimi K3;
            // each covers for the other (V4 Pro reads no images)
            boolean deep = route.tier() == SmartModelRouter.Tier.DEEP || needsVision;
            Set<String> order = new LinkedHashSet<>(deep
                    ? Arrays.asList(intl().getDeepModel(), intl().getFallbackModel(), intl().getDefaultModel())
                    : Arrays.asList(intl().getDefaultModel(), intl().getFallbackModel()));
            Model preferred = mainModel(catalog);
            if (preferred != null && needsVision && !preferred.supportsVision()) preferred = null;
            for (String id : preferred != null ? Set.<String>of() : order) {
                preferred = candidates.stream().filter(m -> m.id().equals(id)).findFirst().orElse(null);
                if (preferred != null) break;
            }
            if (preferred != null) exact = preferred;
        }
        if (exact == null) {
            exact = candidates.stream().filter(m -> m.id().equals(catalog.defaultModel())).findFirst()
                    .orElse(candidates.isEmpty() ? null : candidates.get(0));
        }
        if (exact == null) throw new AccountException(AccountException.Kind.CONFLICT,
                LangText.of("当前平台没有支持本次任务的模型", "This platform has no model supporting this task"));
        return new SmartModelRouter.RouteDecision(route.requestedModel(), exact.id(), exact.name(),
                route.tier(), route.reasoningEffort(), route.routed());
    }

    public String failover(List<String> candidates, String currentModel, Set<String> tried, boolean vision) {
        if (candidates == null) return null;
        Catalog catalog = current();
        // intl: the configured failover chain has qwen (Alibaba-only hosts); use the backup, then V4 Pro where the backup was tried or is missing
        if ("openrouter".equals(catalog.provider()) || catalog.mainModel() != null) {
            candidates = Arrays.asList(intl().getFallbackModel(), intl().getDefaultModel()); // an unset one is skipped below
        }
        if (offered(catalog) != null) candidates = offeredBackups(catalog, candidates, vision);
        for (String candidate : candidates) {
            if (candidate == null || candidate.isBlank() || candidate.equalsIgnoreCase(currentModel)
                    || tried != null && tried.contains(candidate.toLowerCase(Locale.ROOT))) continue;
            Model model = catalog.models().stream().filter(m -> m.id().equals(candidate))
                    .filter(Model::supportsTools).filter(m -> !vision || m.supportsVision()).findFirst().orElse(null);
            if (model != null) return model.id();
        }
        return null;
    }

    /** One the website's list leaves out gives its place to the next model on that list, so the chain never gets longer. */
    private List<String> offeredBackups(Catalog catalog, List<String> chain, boolean vision) {
        List<String> listed = offeredToolModels(catalog, vision).stream().map(Model::id).toList();
        Iterator<String> spare = listed.stream().filter(id -> !chain.contains(id)).iterator();
        List<String> backups = new ArrayList<>();
        for (String id : chain) {
            if (listed.contains(id)) backups.add(id);
            else if (spare.hasNext()) backups.add(spare.next());
        }
        return backups;
    }

    private static boolean validPrice(Object value) {
        try { double n = Double.parseDouble(String.valueOf(value)); return Double.isFinite(n) && n >= 0; }
        catch (Exception e) { return false; }
    }
    private static double number(Object value) { return Double.parseDouble(String.valueOf(value)); }
    private static int integer(Object value) { return value instanceof Number n ? Math.max(0, n.intValue()) : 0; }
}
