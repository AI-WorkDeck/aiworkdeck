// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import com.checkba.config.AiRegionProperties;
import com.checkba.model.entity.PlatformAiKey;
import com.checkba.repository.PlatformAiKeyRepository;
import com.checkba.util.ClientIp;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.io.File;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * May a person on our own international server use a closed-weight model (dev-board#2990)? Asked by {@link AiRegionPolicy} on every
 * check; off unless {@code ai.region.server.families} names the family, so a self-hosted server never offers one.
 *
 * <p>The website cannot answer this for a server: it sees the server's address, not the person's. So the server looks at the address
 * its own proxy reports ({@link ClientIp}, never a header or field a client can set) in a country database on its own disk.
 *
 * <p>All of these must hold, anything else means no:
 * <ol>
 *   <li>the website allowed the family when it issued this user's key (stored with the key);</li>
 *   <li>the user made a request of their own within {@code lifetime-hours}, and <b>every</b> country seen in that time is on the
 *       family's list. An address without a known country counts as not on it. One look at the mainland is enough to say no;</li>
 *   <li>when the check runs inside a web request, that request's own country is on the list too (a guest of the user, say).</li>
 * </ol>
 * Only "user, country, time" is kept, in memory, for those hours. No address is kept, logged or sent anywhere. After a restart nothing
 * is known until the user's next request.
 */
@Service
@Slf4j
public class ServerAiRegion {

    private static final String UNKNOWN = "";
    private static final String REQUEST_COUNTRY = ServerAiRegion.class.getName() + ".country";

    private final AiRegionProperties.Server settings;
    private final PlatformAiKeyRepository keys;
    private final CountryDatabase database;
    private final Map<Long, Map<String, Instant>> seen = new ConcurrentHashMap<>();
    private volatile Instant swept = Instant.EPOCH;
    Supplier<Instant> clock = Instant::now;

    @Autowired
    public ServerAiRegion(AiRegionProperties properties, PlatformAiKeyRepository keys) {
        this.settings = properties.getServer();
        this.keys = keys;
        String path = settings.getCountryDb();
        this.database = path == null || path.isBlank() ? null : new CountryDatabase(new File(path.trim()), () -> clock.get());
    }

    private boolean on() {
        return settings.getFamilies() != null && settings.getFamilies().stream().anyMatch(f -> f != null && !f.isBlank());
    }

    private boolean on(AiRegionPolicy.Family family) {
        return settings.getFamilies() != null && settings.getFamilies().stream()
                .anyMatch(f -> f != null && f.trim().equalsIgnoreCase(family.name()));
    }

    /** The user of the web request being handled is known: remember the country it came from. Never throws. */
    public void saw(Long userId) {
        if (userId == null || !on()) return;
        HttpServletRequest request = request();
        if (request == null) return;
        Instant now = clock.get();
        seen.computeIfAbsent(userId, id -> new ConcurrentHashMap<>()).put(countryOf(request), now);
        if (swept.plus(Duration.ofHours(1)).isBefore(now)) {
            swept = now;
            seen.values().forEach(countries -> countries.values().removeIf(at -> !fresh(at, now)));
            seen.values().removeIf(Map::isEmpty);
        }
    }

    /** @param listed is this country on the family's list; false for mainland China, Hong Kong, Macau and unknown */
    AiRegionPolicy.Verdict verdict(AiRegionPolicy.Family family, Predicate<String> listed) {
        if (!on(family)) return AiRegionPolicy.Verdict.SWITCH_OFF;
        Long user = PlatformAiUserScope.current();
        if (user == null) return AiRegionPolicy.Verdict.SWITCH_OFF;
        Instant now = clock.get();
        List<String> countries = seen.getOrDefault(user, Map.of()).entrySet().stream()
                .filter(e -> fresh(e.getValue(), now)).map(Map.Entry::getKey).toList();
        if (countries.isEmpty()) return AiRegionPolicy.Verdict.SWITCH_OFF;
        if (!countries.stream().allMatch(listed)) return AiRegionPolicy.Verdict.REGION;
        HttpServletRequest request = request();
        if (request != null && !listed.test(countryOf(request))) return AiRegionPolicy.Verdict.REGION;
        return allowedByWebsite(user, family) ? AiRegionPolicy.Verdict.ALLOWED : AiRegionPolicy.Verdict.SWITCH_OFF;
    }

    private boolean fresh(Instant at, Instant now) {
        return at.plus(Duration.ofHours(Math.max(0, settings.getLifetimeHours()))).isAfter(now);
    }

    private boolean allowedByWebsite(Long user, AiRegionPolicy.Family family) {
        try {
            String stored = keys.findByUserId(user).map(PlatformAiKey::getClosedWeight).orElse(null);
            return stored != null && Arrays.asList(stored.split(",")).contains(family.name().toLowerCase(Locale.ROOT));
        } catch (RuntimeException e) {
            log.warn("Closed-weight check: the key record cannot be read ({})", e.getClass().getSimpleName());
            return false;
        }
    }

    /** What {@link PlatformAiKey#getClosedWeight} keeps of the website's {@code aiRegion}: the families it allows. */
    static String allowedFamilies(Object aiRegion) {
        var parsed = AiRegionPolicy.parse(aiRegion, Instant.EPOCH);
        if (parsed == null) return null;
        String families = Arrays.stream(AiRegionPolicy.Family.values())
                .filter(f -> parsed.closedWeight().get(f) && parsed.familiesEnabled().get(f))
                .map(f -> f.name().toLowerCase(Locale.ROOT)).collect(Collectors.joining(","));
        return families.isEmpty() ? null : families;
    }

    private static HttpServletRequest request() {
        return RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes a ? a.getRequest() : null;
    }

    /** Looked up once per request; {@link #UNKNOWN} when the database has no answer. */
    private String countryOf(HttpServletRequest request) {
        try {
            if (request.getAttribute(REQUEST_COUNTRY) instanceof String known) return known;
            String found = database == null ? null : database.country(ClientIp.of(request));
            String country = found == null ? UNKNOWN : found;
            request.setAttribute(REQUEST_COUNTRY, country);
            return country;
        } catch (RuntimeException e) {
            return UNKNOWN; // a request that is already over, for example
        }
    }
}
