// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.bidleads;

import com.checkba.service.LangText;
import com.checkba.service.account.AccountService;
import com.checkba.service.ai.mcp.PluginMcpException;
import com.checkba.service.platform.ExternalProviderResolver;
import com.checkba.service.platform.ExternalServiceProvider;
import com.checkba.service.platform.GatewayException;
import com.checkba.service.platform.PaidCallScope;
import com.checkba.service.platform.PaidServicePrices;
import com.checkba.service.platform.PlatformGatewayClient;
import com.checkba.service.site.SiteProfileService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * Official Website Platform Gateway adapter for bid/tender leads (v1 sole channel per Item 775).
 *
 * <p>Calls {@code POST /api/gateway/qichacha/search_tenders} and {@code POST /api/gateway/qichacha/get_tender_detail}
 * via {@link PlatformGatewayClient}, structurally unwraps SSE/JSON-RPC/MCP envelopes, and normalizes via
 * {@link BidLeadNormalizer}.
 *
 * <p>Cost &amp; privacy invariants:
 * <ul>
 *   <li>Caches {@code detail(userId, leadId)} for 15 minutes per {@code (account, leadId)} so repeated clicks,
 *       1-click bid preparation, and retries never double-bill.</li>
 *   <li>Strictly whitelists the 14 live {@code search_tenders} parameters (never sends {@code cursor}, {@code limit},
 *       {@code userRequest}, or invalid {@code TenderIndustries} such as {@code "法律服务"}).</li>
 *   <li>Never hardcodes prices; reads them from {@link PaidServicePrices}, and refuses every paid call whose
 *       price the user has not seen (dev-board#2934).</li>
 *   <li>Never logs raw tender bodies or contact phone numbers.</li>
 * </ul>
 */
@Component
public class PlatformGatewayBidLeadAdapter implements BidLeadAdapter {

    public static final String SERVICE = ExternalServiceProvider.QICHACHA;
    public static final String SEARCH_OP = "search_tenders";
    public static final String DETAIL_OP = "get_tender_detail";
    private static final int GATEWAY_TIMEOUT_SECONDS = 60;
    static final long DETAIL_CACHE_TTL_MS = Duration.ofMinutes(15).toMillis();
    private static final int MAX_DETAIL_CACHE_ENTRIES = 256;

    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final Pattern ISO_DATE = Pattern.compile("^\\d{4}-\\d{2}-\\d{2}$");
    // Strip all 4 hyphen/dash variants matching frontend leads-core.js: ASCII '-', en-dash '–', em-dash '—', fullwidth '－'.
    private static final Pattern REGION_HYPHENS = Pattern.compile("[\\-\\u2013\\u2014\\uFF0D]+");

    private static final Set<String> VALID_INFO_TYPES = Set.of("招标公告", "中标公告");
    private static final Set<String> VALID_BID_STATUSES = Set.of(
            "预告", "招标", "招标变更", "澄清答疑",
            "开标", "中标候选", "中标成交", "中标变更", "合同验收", "废标流标终止"
    );
    private static final Set<String> VALID_PROCUREMENT_METHODS = Set.of(
            "公开招标", "邀请招标", "询价", "竞争性谈判", "竞争性磋商", "单一来源", "框架协议", "竞价"
    );
    private static final Set<String> VALID_PROCUREMENT_TYPES = Set.of("货物", "工程", "服务");

    /** Exact 24-item live {@code TenderIndustries} enum verified in Phase 0B (note: "法律服务" is NOT in this enum). */
    public static final Set<String> VALID_TENDER_INDUSTRIES = Set.of(
            "工程建筑", "办公文教", "医疗卫生", "服务采购", "机械设备", "水利水电", "能源化工", "弱电安防",
            "信息技术", "交通运输", "市政基建", "农林牧渔", "政府部门", "日用百货", "其他", "材料配件",
            "通讯电子", "仪器仪表", "环保绿化", "服装布料", "制造生产", "家居建材", "食品饮品", "债券发行"
    );

    private record CachedDetail(long cachedAtMs, LeadRecord record) {}

    private final boolean enabled;
    private final ExternalProviderResolver externalProviderResolver;
    private final PlatformGatewayClient platformGatewayClient;
    private final AccountService accountService;
    private final PaidServicePrices paidServicePrices;
    private final SiteProfileService siteProfileService;

    /** Account + leadId scoped 15-min detail cache (prevents double-billing on reopen/prepare/retry). */
    private final LinkedHashMap<String, CachedDetail> detailCache = new LinkedHashMap<>(64, 0.75f, true);
    /** Per-key in-flight single-flight map so concurrent detail calls for the same (user, payer, leadId) share one billable call. */
    private final ConcurrentHashMap<String, CompletableFuture<LeadRecord>> inFlightDetails = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CompletableFuture<BidLeadSearchResult>> inFlightSearches = new ConcurrentHashMap<>();
    LongSupplier clock = System::currentTimeMillis;

    @Autowired
    public PlatformGatewayBidLeadAdapter(
            @Value("${bid-leads.platform-gateway.enabled:true}") boolean enabled,
            @Autowired(required = false) ExternalProviderResolver externalProviderResolver,
            @Autowired(required = false) PlatformGatewayClient platformGatewayClient,
            @Autowired(required = false) AccountService accountService,
            @Autowired(required = false) PaidServicePrices paidServicePrices,
            @Autowired(required = false) SiteProfileService siteProfileService) {
        this.enabled = enabled;
        this.externalProviderResolver = externalProviderResolver;
        this.platformGatewayClient = platformGatewayClient;
        this.accountService = accountService;
        this.paidServicePrices = paidServicePrices;
        this.siteProfileService = siteProfileService;
    }

    public boolean isFeatureEnabled() {
        return enabled;
    }

    public boolean isSignedIn() {
        return platformGatewayClient != null && platformGatewayClient.connected();
    }

    public boolean isGatewayPermitted() {
        if (!enabled || externalProviderResolver == null) return false;
        return externalProviderResolver.resolve(SERVICE) == ExternalServiceProvider.PLATFORM;
    }

    @Override
    public String mode() {
        return "platform-gateway";
    }

    @Override
    public String providerId() {
        return "platform-gateway:qichacha";
    }

    @Override
    public boolean isAvailable(Long userId) {
        return userId != null && isGatewayPermitted() && isSignedIn();
    }

    /** Price texts of one search and one announcement text; empty when not known. */
    public record Prices(String search, String detail) {}

    /**
     * Prices from the official website's table (never hardcoded). With {@code fetch} the website is asked every time
     * (free, waits a few seconds at most), so a changed price is seen at once; the stored table is used only when
     * it cannot answer. Same rule as {@link PaidServicePrices#lookUp()}.
     */
    public Prices prices(boolean fetch) {
        if (paidServicePrices == null) return new Prices("", "");
        try {
            PaidServicePrices.Quote quote = fetch ? paidServicePrices.lookUp() : null;
            String search = quote != null ? paidServicePrices.exactOpPriceText(quote, SERVICE, SEARCH_OP)
                    : paidServicePrices.cachedExactOpPriceText(SERVICE, SEARCH_OP);
            String detail = quote != null ? paidServicePrices.exactOpPriceText(quote, SERVICE, DETAIL_OP)
                    : paidServicePrices.cachedExactOpPriceText(SERVICE, DETAIL_OP);
            return new Prices(search == null ? "" : search, detail == null ? "" : detail);
        } catch (RuntimeException unknown) {
            return new Prices("", "");
        }
    }

    private String payer() {
        return accountService == null ? null : accountService.payer();
    }

    /**
     * The account behind the price on the caller's screen, told by the {@code connectionRevision} that came with it.
     * Empty (no account may pay) when that is no longer the current account, or when none was sent.
     */
    public String payerSeen(Long userId, String revisionShown) {
        String payer = payer();
        return payer != null && connectionRevision(userId, mode(), true).equals(revisionShown) ? payer : "";
    }

    private static PluginMcpException priceNotShown() {
        return new PluginMcpException("price_not_shown", 409, LangText.of(
                "价格还没有显示或已经变动，没有查询，也没有扣费。请看过价格后再点一次。",
                "The price was not shown yet or has changed, so nothing was looked up and nothing was charged. Check the price and click again."));
    }

    /**
     * One paid call: only when the user has already seen today's price ({@code shown} is the price text on screen),
     * and only from the account that price was shown for (the one the caller already named in
     * {@link PaidCallScope}, if any). The gateway client checks the account once more as it sends.
     */
    private PlatformGatewayClient.Result payFor(String op, String shown, Map<String, Object> args) {
        String seen = PaidCallScope.payer();
        String payer = seen != null ? seen : payer();
        requirePriceShown(op, shown);
        if (!java.util.Objects.equals(payer, payer())) throw priceNotShown();
        return PaidCallScope.call(payer, () -> platformGatewayClient.call(SERVICE, op, args, GATEWAY_TIMEOUT_SECONDS));
    }

    /** Refuses a screen whose price belonged to another account. */
    private void requireSameAccount() {
        String seen = PaidCallScope.payer();
        if (seen != null && !seen.equals(payer())) throw priceNotShown();
    }

    private void requirePriceShown(String op, String shown) {
        Prices now = prices(true);
        String price = SEARCH_OP.equals(op) ? now.search() : now.detail();
        if (price.isEmpty()) {
            throw new PluginMcpException("price_unavailable", 409, LangText.of(
                    "没有取到价格，没有查询，也没有扣费。请检查网络后重试。",
                    "The price could not be loaded, so nothing was looked up and nothing was charged. Check your connection and try again."));
        }
        if (!price.equals(shown)) throw priceNotShown();
    }

    /** Non-secret revision digest changing whenever signed-in account, site, or availability changes. */
    public String connectionRevision(Long userId, String mode, boolean available) {
        String payer = accountService != null ? String.valueOf(accountService.payer()) : "";
        String site = siteProfileService != null ? String.valueOf(siteProfileService.currentSite()) : "";
        String material = String.join("|",
                String.valueOf(userId == null ? "" : userId),
                payer,
                site,
                mode == null ? "" : mode,
                String.valueOf(available),
                String.valueOf(enabled));
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(material.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest).substring(0, 16);
        } catch (Exception e) {
            return Integer.toHexString(material.hashCode());
        }
    }

    @Override
    public BidLeadSearchResult search(Long userId, BidLeadSearchQuery query, String priceShown) {
        if (userId == null) {
            throw new IllegalArgumentException(LangText.of("请先登录", "Please sign in first"));
        }
        ensureGatewayReady();
        Map<String, Object> args = buildSearchArguments(query);
        if (args.isEmpty()) {
            throw new IllegalArgumentException(LangText.of(
                    "请至少提供一个检索关键词或筛选条件",
                    "Provide at least one search keyword or filter"));
        }
        requireSameAccount();
        // Two windows asking the same thing at the same moment share one billable call.
        return once(inFlightSearches, userId + "|" + payer() + "|" + args, () ->
                BidLeadNormalizer.normalizeSearch(unwrapGatewayRaw(payFor(SEARCH_OP, priceShown, args)), providerId()));
    }

    @Override
    public LeadRecord detail(Long userId, String leadId, String priceShown) {
        if (userId == null) {
            throw new IllegalArgumentException(LangText.of("请先登录", "Please sign in first"));
        }
        String cleanId = leadId == null ? "" : leadId.trim();
        if (cleanId.isEmpty()) {
            throw new IllegalArgumentException(LangText.of("缺少标讯编号", "leadId is required"));
        }
        ensureGatewayReady();

        requireSameAccount();
        String cacheKey = detailCacheKey(userId, cleanId);
        LeadRecord cached = getCachedDetail(cacheKey);
        if (cached != null) {
            return cached;
        }

        return once(inFlightDetails, cacheKey, () -> {
            // Double-check cache after acquiring single-flight ownership in case a prior owner just finished.
            LeadRecord recheck = getCachedDetail(cacheKey);
            if (recheck != null) return recheck;
            // Strict live schema: only pass required "id"; omit "userRequest" for privacy minimization.
            LeadRecord normalized = BidLeadNormalizer.normalizeDetail(
                    unwrapGatewayRaw(payFor(DETAIL_OP, priceShown, Map.of("id", cleanId))), cleanId, providerId());
            putCachedDetail(cacheKey, normalized);
            return normalized;
        });
    }

    /** Runs {@code work}, or waits for the same work already running under {@code key}. */
    private static <T> T once(ConcurrentHashMap<String, CompletableFuture<T>> inFlight, String key, Supplier<T> work) {
        CompletableFuture<T> created = new CompletableFuture<>();
        CompletableFuture<T> existing = inFlight.putIfAbsent(key, created);
        if (existing != null) return awaitInFlight(existing);
        try {
            T done = work.get();
            created.complete(done);
            return done;
        } catch (Throwable t) {
            created.completeExceptionally(t);
            throw t;
        } finally {
            inFlight.remove(key, created);
        }
    }

    private static <T> T awaitInFlight(CompletableFuture<T> future) {
        try {
            return future.get();
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw upstreamFailed();
        } catch (ExecutionException | CompletionException ee) {
            Throwable cause = ee.getCause();
            if (cause instanceof RuntimeException re) throw re;
            if (cause instanceof Error err) throw err;
            throw upstreamFailed();
        }
    }

    private void ensureGatewayReady() {
        if (!isGatewayPermitted() || platformGatewayClient == null) {
            throw new GatewayException(GatewayException.Kind.SERVICE_DISABLED,
                    LangText.of("标讯服务当前暂未开放，请稍后再试。",
                            "Bid-lead search is not enabled yet. Please try again later."));
        }
        platformGatewayClient.ensureConnected();
    }

    private static GatewayException upstreamFailed() {
        return new GatewayException(GatewayException.Kind.UPSTREAM_FAILED,
                LangText.of("标讯服务暂时不可用，请稍后重试。",
                        "Bid-lead data service is temporarily unavailable. Please try again later."));
    }

    /**
     * Structurally inspects SSE / JSON-RPC / MCP envelopes without relying on error text prefixes.
     * Any JSON-RPC {@code error}, MCP {@code result.isError == true}, missing/empty {@code result.content},
     * or malformed/truncated JSON raises {@link GatewayException.Kind#UPSTREAM_FAILED} so callers never cache
     * or normalize upstream errors into synthetic bid leads.
     */
    static String unwrapGatewayRaw(PlatformGatewayClient.Result result) {
        if (result == null || result.data() == null || result.data().isMissingNode() || result.data().isNull()) {
            throw upstreamFailed();
        }
        String raw = result.data().has("raw") ? result.data().path("raw").asText("") : result.data().toString();
        if (raw == null || raw.isBlank()) {
            throw upstreamFailed();
        }
        try {
            String trimmed = raw.trim();
            if (looksLikeSse(trimmed)) {
                String ssePayload = pickSsePayload(raw);
                if (ssePayload == null || ssePayload.isBlank()) {
                    throw upstreamFailed();
                }
                trimmed = ssePayload.trim();
            }

            if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
                JsonNode root;
                try {
                    root = JSON.readTree(trimmed);
                } catch (JsonProcessingException malformed) {
                    throw upstreamFailed();
                }
                if (root == null || root.isNull() || root.isMissingNode()) {
                    throw upstreamFailed();
                }
                if (root.isArray()) {
                    return trimmed;
                }
                if (!root.isObject()) {
                    throw upstreamFailed();
                }

                // 1. JSON-RPC error envelope
                if (root.has("error") && !root.path("error").isNull()) {
                    throw upstreamFailed();
                }

                // 2. Standard MCP JSON-RPC result envelope
                if (root.has("result")) {
                    return unwrapJsonRpcResult(root.path("result"));
                }

                // 3. JSON-RPC envelope missing both result and error
                if (root.has("jsonrpc")) {
                    throw upstreamFailed();
                }

                // 4. Business gateway envelope { "code": ..., "data": ... }
                if (root.has("code")) {
                    JsonNode codeNode = root.path("code");
                    boolean ok = (codeNode.isTextual() && "ok".equalsIgnoreCase(codeNode.asText("")))
                            || (codeNode.isIntegralNumber() && codeNode.asInt(-1) == 0);
                    if (!ok) {
                        throw upstreamFailed();
                    }
                    JsonNode dataNode = root.path("data");
                    if (dataNode.isMissingNode() || dataNode.isNull()) {
                        throw upstreamFailed();
                    }
                    return dataNode.isTextual() ? dataNode.asText("") : dataNode.toString();
                }

                // 5. Direct business JSON payload (e.g., {"标讯列表": ...} or {"基本信息": ...})
                return trimmed;
            }

            if (trimmed.startsWith("Error from MCP server:") || trimmed.contains("validation error for call[")) {
                throw upstreamFailed();
            }
            return trimmed;
        } catch (GatewayException ge) {
            throw ge;
        } catch (RuntimeException unexpected) {
            throw upstreamFailed();
        }
    }

    private static String unwrapJsonRpcResult(JsonNode resNode) {
        if (resNode == null || !resNode.isObject()) {
            throw upstreamFailed();
        }
        // Structured MCP failure flag: ALWAYS treat as upstream failure regardless of text prefix.
        if (resNode.path("isError").asBoolean(false)) {
            throw upstreamFailed();
        }
        if (resNode.has("content")) {
            JsonNode content = resNode.path("content");
            if (!content.isArray() || content.isEmpty()) {
                throw upstreamFailed();
            }
            StringBuilder sb = new StringBuilder();
            for (JsonNode item : content) {
                if (item != null && item.isObject() && "text".equals(item.path("type").asText(""))) {
                    sb.append(item.path("text").asText(""));
                }
            }
            String text = sb.toString().trim();
            if (text.isEmpty() || text.contains("validation error for call[")) {
                throw upstreamFailed();
            }
            return text;
        }
        if (resNode.has("structuredContent") && resNode.path("structuredContent").isObject()
                && !resNode.path("structuredContent").isEmpty()) {
            return resNode.path("structuredContent").toString();
        }
        // Missing content / empty result envelope is a malformed failure response, not a valid tender payload.
        throw upstreamFailed();
    }

    private static boolean looksLikeSse(String body) {
        for (String line : body.split("\n")) {
            if (line.trim().startsWith("data:")) {
                return true;
            }
        }
        return false;
    }

    private static String pickSsePayload(String responseBody) {
        List<String> events = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        for (String rawLine : responseBody.split("\n")) {
            String line = rawLine.trim();
            if (line.isEmpty()) {
                if (current.length() > 0) {
                    events.add(current.toString());
                    current.setLength(0);
                }
                continue;
            }
            if (!line.startsWith("data:")) {
                continue;
            }
            String dataContent = line.substring(5).trim();
            if (dataContent.isEmpty() || "[DONE]".equals(dataContent)) {
                continue;
            }
            if (current.length() > 0) {
                current.append('\n');
            }
            current.append(dataContent);
        }
        if (current.length() > 0) {
            events.add(current.toString());
        }
        if (events.isEmpty()) {
            return "";
        }
        for (int i = events.size() - 1; i >= 0; i--) {
            String event = events.get(i);
            if (!event.startsWith("{")) continue;
            try {
                JsonNode parsed = JSON.readTree(event);
                if (parsed.isObject() && (parsed.has("result") || parsed.has("error"))) {
                    return event;
                }
            } catch (JsonProcessingException ignored) {
                // Return the malformed event to trigger structured UPSTREAM_FAILED in caller
                return event;
            }
        }
        return events.get(events.size() - 1);
    }

    /**
     * Strict 14-field live {@code search_tenders} argument builder (Phase 0B verified).
     * Never sends {@code cursor}, {@code limit}, {@code pageSize}, {@code userRequest}, or unsupported industries.
     */
    static Map<String, Object> buildSearchArguments(BidLeadSearchQuery q) {
        Map<String, Object> args = new LinkedHashMap<>();
        if (q == null) return args;

        List<String> keywords = q.keywords().stream()
                .map(s -> s == null ? "" : s.trim())
                .filter(s -> !s.isEmpty())
                .distinct()
                .limit(10)
                .toList();
        if (!keywords.isEmpty()) args.put("keywords", keywords);

        List<String> bidStatuses = q.bidStatuses().stream()
                .map(s -> s == null ? "" : s.trim())
                .filter(VALID_BID_STATUSES::contains)
                .distinct()
                .toList();
        if (!bidStatuses.isEmpty()) {
            args.put("bidStatuses", bidStatuses);
        } else {
            List<String> infoTypes = q.infoTypes().stream()
                    .map(s -> s == null ? "" : s.trim())
                    .filter(VALID_INFO_TYPES::contains)
                    .distinct()
                    .toList();
            if (!infoTypes.isEmpty()) args.put("infoTypes", infoTypes);
        }

        if (isIsoDate(q.beginDate())) args.put("beginDate", q.beginDate().trim());
        if (isIsoDate(q.endDate())) args.put("endDate", q.endDate().trim());

        // Live Phase 0B: regions MUST NOT contain hyphens (strip '-' when user pastes "广东省-广州市-番禺区").
        List<String> regions = q.regions().stream()
                .map(PlatformGatewayBidLeadAdapter::normalizeRegionForQuery)
                .filter(s -> s.length() >= 2)
                .distinct()
                .limit(20)
                .toList();
        if (!regions.isEmpty()) args.put("regions", regions);

        List<String> methods = q.procurementMethods().stream()
                .map(s -> s == null ? "" : s.trim())
                .filter(VALID_PROCUREMENT_METHODS::contains)
                .distinct()
                .toList();
        if (!methods.isEmpty()) args.put("procurementMethods", methods);

        List<String> types = q.procurementTypes().stream()
                .map(s -> s == null ? "" : s.trim())
                .filter(VALID_PROCUREMENT_TYPES::contains)
                .distinct()
                .toList();
        if (!types.isEmpty()) args.put("procurementTypes", types);

        // Live Phase 0B: TenderIndustries is PascalCase & strictly restricted to 24 enum values (no "法律服务").
        List<String> industries = q.industries().stream()
                .map(s -> s == null ? "" : s.trim())
                .filter(VALID_TENDER_INDUSTRIES::contains)
                .distinct()
                .toList();
        if (!industries.isEmpty()) args.put("TenderIndustries", industries);

        if (isNonNegative(q.budgetMin())) args.put("budgetMin", q.budgetMin());
        if (isNonNegative(q.budgetMax())) args.put("budgetMax", q.budgetMax());
        if (isNonNegative(q.winningAmountMin())) args.put("winningAmountMin", q.winningAmountMin());
        if (isNonNegative(q.winningAmountMax())) args.put("winningAmountMax", q.winningAmountMax());

        if (q.smartSort() != null) args.put("smartSort", q.smartSort());

        return args;
    }

    static String normalizeRegionForQuery(String raw) {
        if (raw == null) return "";
        return REGION_HYPHENS.matcher(raw).replaceAll("").replaceAll("\\s+", "").trim();
    }

    private static boolean isIsoDate(String value) {
        return value != null && ISO_DATE.matcher(value.trim()).matches();
    }

    private static boolean isNonNegative(Double value) {
        return value != null && Double.isFinite(value) && value >= 0;
    }

    private String detailCacheKey(Long userId, String leadId) {
        String acct = accountService != null ? String.valueOf(accountService.payer()) : "";
        return userId + "|" + acct + "|" + leadId;
    }

    private synchronized LeadRecord getCachedDetail(String key) {
        CachedDetail entry = detailCache.get(key);
        if (entry == null) return null;
        long nowMs = clock.getAsLong();
        if (nowMs - entry.cachedAtMs() > DETAIL_CACHE_TTL_MS || nowMs < entry.cachedAtMs()) {
            detailCache.remove(key);
            return null;
        }
        return entry.record();
    }

    private synchronized void putCachedDetail(String key, LeadRecord record) {
        long nowMs = clock.getAsLong();
        // Evict expired entries first, then oldest if still above cap.
        Iterator<Map.Entry<String, CachedDetail>> it = detailCache.entrySet().iterator();
        while (it.hasNext()) {
            CachedDetail val = it.next().getValue();
            if (nowMs - val.cachedAtMs() > DETAIL_CACHE_TTL_MS) it.remove();
        }
        detailCache.put(key, new CachedDetail(nowMs, record));
        while (detailCache.size() > MAX_DETAIL_CACHE_ENTRIES) {
            String oldestKey = detailCache.keySet().iterator().next();
            detailCache.remove(oldestKey);
        }
    }
}
