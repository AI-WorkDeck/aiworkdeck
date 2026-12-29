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
import org.springframework.scheduling.annotation.Scheduled;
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
 *   <li>the user asked the AI something, or opened the model list, within {@code lifetime-hours} ({@link #asked}). Other requests
 *       (polling, a server passing on the user's token) never make anyone eligible;</li>
 *   <li><b>every</b> country any request of the user came from in that time is on the family's list ({@link #saw}). An address without
 *       a known country counts as not on it. One look at the mainland is enough to say no;</li>
 *   <li>the same two hold for the person asking, when that is not the user who pays (a client of the lawyer);</li>
 *   <li>when the check runs inside a web request, that request's own country is on the list too.</li>
 * </ol>
 * Only "user, country, time" is kept, in memory, for at most {@link #MAX_HOURS} hours. No address is kept, logged or sent anywhere.
 * After a restart nothing is known until the user's next question.
 */
@Service
@Slf4j
public class ServerAiRegion {

    /** What {@code legal/PRIVACY.md} promises; the setting can only be shorter. */
    static final int MAX_HOURS = 6;
    /** Everything counts, and is kept, five minutes less than that, so that the sweep has deleted it in time. */
    private static final Duration LONGEST = Duration.ofHours(MAX_HOURS).minusMinutes(5);
    private static final String UNKNOWN = "";
    private static final String REQUEST_COUNTRY = ServerAiRegion.class.getName() + ".country";

    private final AiRegionProperties.Server settings;
    private final PlatformAiKeyRepository keys;
    private final CountryDatabase database;
    private final Map<Long, Map<String, Instant>> seen = new ConcurrentHashMap<>();
    private final Map<Long, Instant> askedAt = new ConcurrentHashMap<>();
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
        String country = countryOf(request);
        Instant now = clock.get();
        seen.compute(userId, (id, known) -> {
            Map<String, Instant> countries = known == null ? new ConcurrentHashMap<>() : known;
            countries.put(country, now);
            return countries;
        });
    }

    /** The web request being handled is this person asking the AI, or opening the model list. Never throws. */
    public void asked(Long userId) {
        if (userId == null || !on() || request() == null) return;
        saw(userId);
        askedAt.put(userId, clock.get());
    }

    /** Deletes what no longer counts, also when nobody visits. */
    @Scheduled(fixedDelay = 60_000)
    void sweep() {
        Instant now = clock.get();
        askedAt.values().removeIf(at -> !fresh(at, now));
        for (Long user : seen.keySet()) {
            seen.computeIfPresent(user, (id, countries) -> {
                countries.values().removeIf(at -> !fresh(at, now));
                return countries.isEmpty() ? null : countries;
            });
        }
    }

    /** People something is kept about. */
    int kept() { return Math.max(seen.size(), askedAt.size()); }

    /** @param listed is this country on the family's list; false for mainland China, Hong Kong, Macau and unknown */
    AiRegionPolicy.Verdict verdict(AiRegionPolicy.Family family, Predicate<String> listed) {
        if (!on(family)) return AiRegionPolicy.Verdict.SWITCH_OFF;
        Long user = PlatformAiUserScope.current();
        if (user == null) return AiRegionPolicy.Verdict.SWITCH_OFF;
        AiRegionPolicy.Verdict person = whereabouts(user, listed);
        Long asker = PlatformAiUserScope.asker();
        if (person == AiRegionPolicy.Verdict.ALLOWED && asker != null) person = whereabouts(asker, listed);
        if (person != AiRegionPolicy.Verdict.ALLOWED) return person;
        HttpServletRequest request = request();
        if (request != null && !listed.test(countryOf(request))) return AiRegionPolicy.Verdict.REGION;
        return allowedByWebsite(user, family) ? AiRegionPolicy.Verdict.ALLOWED : AiRegionPolicy.Verdict.SWITCH_OFF;
    }

    private AiRegionPolicy.Verdict whereabouts(Long person, Predicate<String> listed) {
        Instant now = clock.get();
        List<String> countries = seen.getOrDefault(person, Map.of()).entrySet().stream()
                .filter(e -> fresh(e.getValue(), now)).map(Map.Entry::getKey).toList();
        if (!countries.stream().allMatch(listed)) return AiRegionPolicy.Verdict.REGION;
        Instant asked = askedAt.get(person);
        return !countries.isEmpty() && asked != null && fresh(asked, now) ? AiRegionPolicy.Verdict.ALLOWED : AiRegionPolicy.Verdict.SWITCH_OFF;
    }

    private boolean fresh(Instant at, Instant now) {
        Duration set = Duration.ofHours(Math.max(0, settings.getLifetimeHours()));
        return at.plus(set.compareTo(LONGEST) < 0 ? set : LONGEST).isAfter(now);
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
