// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import com.checkba.config.AiRegionProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * Closed-weight model region rule (item 302, approved by the GM 2026-12-17). The single place that decides whether a
 * closed-weight model (Anthropic, OpenAI, Google, including OpenRouter {@code ~} aliases) may be offered or sent.
 *
 * <p><b>Platform (AWD_CLOUD on intl)</b>: allowed only when the website's {@code aiRegion} verdict (switch on AND the
 * server-observed country on that family's list) says so, the verdict is at most {@code ai.region.cache-ttl-hours} old,
 * the country is also on the desktop copy of the list and not CN/HK/MO, and no client signal narrows it.
 * With every switch off (today) this is exactly the 0.95.1 behaviour: every closed-weight model is hidden.
 *
 * <p><b>BYOK</b> is not gated (GM decision 2026-12-17): the user's own key is left to the providers.
 *
 * <p><b>Team servers</b> ({@code security.local-mode=false}): the platform channel gets open-weight models only. Our own
 * international server is the exception, by its own rule for the country, see {@link ServerAiRegion} (dev-board#2990).
 *
 * <p>Client-reported signals (OS locale, timezone, {@code ai.networkRegion}, {@link NetworkRegionService}) may only narrow.
 * Open-weight models are never affected.
 */
@Service
@Slf4j
public class AiRegionPolicy {

    public enum Family { ANTHROPIC, OPENAI, GOOGLE }

    /** Why a model is not offered. {@code REGION} drives the "not available in your region" line. */
    public enum Verdict { ALLOWED, SWITCH_OFF, REGION }

    /** Never on any list, whatever a provider page says. */
    public static final Set<String> NEVER_COUNTRIES = Set.of("CN", "HK", "MO");

    private static final String MACHINE = "machine";

    /** What the website observed at one key exchange. {@code receivedAt} is local time (immune to clock skew). */
    public record ObservedRegion(String country, Map<Family, Boolean> closedWeight,
                                 Map<Family, Boolean> familiesEnabled, Instant receivedAt) {}

    private final AiRegionProperties properties;
    private final Map<String, ObservedRegion> observed = new ConcurrentHashMap<>();
    Supplier<Instant> clock = Instant::now;

    @Autowired(required = false)
    private NetworkRegionService networkRegionService;

    /** The rule of a server; answers no for every family unless {@code ai.region.server} switches it on. */
    @Autowired(required = false)
    private ServerAiRegion serverRegion;

    /** Desktop. Servers ({@code false}) never record the website's country: it is the server's own, not the person's. */
    @Value("${security.local-mode:false}")
    private boolean localMode = true;

    /** Re-runs a key exchange when the platform verdict is stale (set by {@link PlatformAiChannel}). */
    private volatile Runnable staleRefresher;

    public AiRegionPolicy(AiRegionProperties properties) {
        this.properties = properties != null ? properties : new AiRegionProperties();
    }

    /** For tests and callers built by hand: the shipped lists, no client narrowing. */
    public static AiRegionPolicy withDefaults() { return new AiRegionPolicy(new AiRegionProperties()); }

    void setNetworkRegionServiceForTest(NetworkRegionService s) { this.networkRegionService = s; }
    void setStaleRefresher(Runnable r) { this.staleRefresher = r; }
    void setLocalModeForTest(boolean v) { this.localMode = v; }
    void setServerRegionForTest(ServerAiRegion s) { this.serverRegion = s; }

    // ---------------- family ----------------

    /** Closed-weight family of a model id ({@code ~} latest-aliases included), or null for open-weight models. */
    public static Family familyOf(String modelId) {
        if (modelId == null) return null;
        String id = modelId.trim().toLowerCase(Locale.ROOT).replaceFirst("^~+", "");
        for (Family f : Family.values()) {
            if (id.startsWith(f.name().toLowerCase(Locale.ROOT) + "/")) return f;
        }
        return null;
    }

    public static boolean isClosedWeight(String modelId) { return familyOf(modelId) != null; }

    // ---------------- observed region (from key exchanges) ----------------

    /**
     * Records the {@code aiRegion} of a key-exchange response. A response without it (older website) clears what we
     * had, so an old verdict is never kept alive past a newer exchange.
     *
     * @param userId the per-user key owner, or null for this machine's own connection
     */
    public void record(Long userId, Object aiRegion) {
        if (!localMode) { // a server has its own rule
            if (serverRegion != null) serverRegion.keyIssued(userId);
            return;
        }
        String key = userId == null ? MACHINE : "u:" + userId;
        ObservedRegion parsed = parse(aiRegion, clock.get());
        if (parsed == null) observed.remove(key);
        else observed.put(key, parsed);
    }

    static ObservedRegion parse(Object raw, Instant receivedAt) {
        if (!(raw instanceof Map<?, ?> map)) return null;
        String country = map.get("country") instanceof String c && c.trim().matches("[A-Za-z]{2}")
                ? c.trim().toUpperCase(Locale.ROOT) : null;
        return new ObservedRegion(country, flags(map.get("closedWeight")), flags(map.get("familiesEnabled")), receivedAt);
    }

    private static Map<Family, Boolean> flags(Object raw) {
        Map<Family, Boolean> out = new EnumMap<>(Family.class);
        for (Family f : Family.values()) {
            out.put(f, raw instanceof Map<?, ?> m && Boolean.TRUE.equals(m.get(f.name().toLowerCase(Locale.ROOT))));
        }
        return out;
    }

    /** The families an {@code aiRegion} allows: on, and allowed for the countries it was asked for. Empty when it says nothing. */
    static Set<Family> allowedFamilies(Object aiRegion) {
        ObservedRegion parsed = parse(aiRegion, Instant.EPOCH);
        Set<Family> allowed = java.util.EnumSet.noneOf(Family.class);
        if (parsed != null) for (Family f : Family.values()) {
            if (parsed.closedWeight().get(f) && parsed.familiesEnabled().get(f)) allowed.add(f);
        }
        return allowed;
    }

    // ---------------- what a server tells the website ----------------

    /**
     * The countries of this person, for the website ({@code X-AWD-Person-Country}); it would otherwise see only the server's address.
     * Null on a desktop, which speaks for itself.
     */
    String personCountries(Long userId) {
        if (localMode) return null;
        return serverRegion == null ? ServerAiRegion.NOT_KNOWN : serverRegion.statement(userId, true);
    }

    /** As above, for a model call or the model list of a firm account, for the people in {@link PlatformAiUserScope}. */
    String personCountriesForCall() {
        if (localMode) return null;
        return serverRegion == null ? ServerAiRegion.NOT_KNOWN : serverRegion.statementForCall();
    }

    /** On a server, the verdict on each family for the people in {@link PlatformAiUserScope}, to tell lists made under different ones apart. */
    String verdictsForCall() {
        if (localMode) return null;
        return java.util.Arrays.stream(Family.values()).map(f -> serverVerdict(f).name()).collect(java.util.stream.Collectors.joining(","));
    }

    private Verdict serverVerdict(Family f) {
        return serverRegion == null ? Verdict.SWITCH_OFF : serverRegion.verdict(f, country -> listed(f, country));
    }

    /** The fresh observed region for this user (falling back to the machine connection), else null. */
    ObservedRegion current() {
        Long user = PlatformAiUserScope.current();
        ObservedRegion r = user != null ? observed.get("u:" + user) : null;
        if (r == null) r = observed.get(MACHINE);
        if (r == null) return null;
        Duration ttl = Duration.ofHours(Math.max(0, properties.getCacheTtlHours()));
        return r.receivedAt().plus(ttl).isAfter(clock.get()) ? r : null;
    }

    /** Server-observed country (fresh), or null. */
    public String observedCountry() {
        ObservedRegion r = current();
        return r == null ? null : r.country();
    }

    // ---------------- decisions ----------------

    /** Platform channel (intl OpenRouter account). */
    public Verdict platform(String modelId) {
        Family f = familyOf(modelId);
        if (f == null) return Verdict.ALLOWED;
        if (!localMode) return serverVerdict(f);
        ObservedRegion r = current();
        if (r == null) {
            Runnable refresher = staleRefresher;
            if (refresher != null) refresher.run();
            return Verdict.SWITCH_OFF; // nothing observed: deny, but we cannot claim a region reason
        }
        if (!Boolean.TRUE.equals(r.familiesEnabled().get(f))) return Verdict.SWITCH_OFF;
        boolean ok = Boolean.TRUE.equals(r.closedWeight().get(f)) && listed(f, r.country()) && !narrowedByClient();
        return ok ? Verdict.ALLOWED : Verdict.REGION;
    }

    public boolean allowsPlatform(String modelId) { return platform(modelId) == Verdict.ALLOWED; }

    private boolean listed(Family f, String country) {
        if (country == null || NEVER_COUNTRIES.contains(country)) return false;
        Map<String, List<String>> lists = properties.getCountries();
        List<String> list = lists == null ? null : lists.get(f.name().toLowerCase(Locale.ROOT));
        return list != null && list.stream().anyMatch(c -> c != null && c.trim().equalsIgnoreCase(country));
    }

    /** Local signals may only narrow: a mainland-China verdict from this machine denies closed-weight models. */
    private boolean narrowedByClient() {
        NetworkRegionService n = networkRegionService;
        if (n == null) return false;
        try {
            return n.effectiveRegion() != AllowedModels.Region.INTERNATIONAL;
        } catch (RuntimeException e) {
            return true; // when unsure, deny
        }
    }
}
