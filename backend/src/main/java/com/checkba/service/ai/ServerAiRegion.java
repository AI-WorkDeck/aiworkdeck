// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import com.checkba.config.AiRegionProperties;
import com.checkba.util.ClientIp;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.io.File;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * May a person on our own international server use a closed-weight model (dev-board#2990)? Asked by {@link AiRegionPolicy} on every
 * check; off unless {@code ai.region.server.families} names the family, so a self-hosted server never offers one.
 *
 * <p>The website cannot answer this for a server: it sees the server's address, not the person's. So the server looks at the address
 * its own proxy reports ({@link ClientIp}, never a header or field a client can set) in a country database on its own disk.
 *
 * <p>All of these must hold, anything else means no:
 * <ol>
 *   <li>the website allows the family for the countries we name, and has set the user's key to match ({@link #ask}). No answer,
 *       a failed one and an older website all mean no;</li>
 *   <li>the user asked the AI something, or opened the model list, within {@code lifetime-hours} ({@link #asked}). Other requests
 *       (polling, a server passing on the user's token) never make anyone eligible;</li>
 *   <li><b>every</b> country any request of the user came from in that time is on the family's list ({@link #saw}). An address without
 *       a known country counts as not on it. One look at the mainland is enough to say no;</li>
 *   <li>the same two hold for the person asking, when that is not the user who pays (a client of the lawyer);</li>
 *   <li>when the check runs inside a web request, that request's own country is on the list too.</li>
 * </ol>
 * Only "user, country, time" is kept, in memory, for at most {@link #MAX_HOURS} hours. The country codes go to our own website with
 * requests about the user's key ({@link #statement}). No address is kept, logged or sent anywhere.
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
    /** The {@link #statement} for "we do not know"; the website allows no closed-weight family for it. */
    static final String NOT_KNOWN = "unknown";
    /** An answer of the website counts this long, a failed request is repeated after a minute. */
    private static final Duration ANSWER = Duration.ofMinutes(10), FAILED = Duration.ofMinutes(1), KEEP_ANSWER = Duration.ofMinutes(15);
    /** A check waits this long for the first answer, counted from the moment the website was asked. */
    private static final Duration WAIT = Duration.ofSeconds(5);
    private static final String REQUEST_COUNTRY = ServerAiRegion.class.getName() + ".country";

    private final AiRegionProperties.Server settings;
    private final PlatformAiKeyService keys;
    private final CountryDatabase database;
    private final Map<Long, Map<String, Instant>> seen = new ConcurrentHashMap<>();
    private final Map<Long, Instant> askedAt = new ConcurrentHashMap<>();
    private final Map<Long, Answer> answers = new ConcurrentHashMap<>();
    Executor pool = Executors.newFixedThreadPool(8, r -> {
        Thread thread = new Thread(r, "ai-region");
        thread.setDaemon(true);
        return thread;
    });
    Supplier<Instant> clock = Instant::now;

    @Autowired
    public ServerAiRegion(AiRegionProperties properties, @Lazy PlatformAiKeyService keys) {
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
        boolean[] added = {false};
        seen.compute(userId, (id, known) -> {
            Map<String, Instant> countries = known == null ? new ConcurrentHashMap<>() : known;
            added[0] = countries.put(country, now) == null;
            return countries;
        });
        if (added[0] && answers.containsKey(userId)) tellWebsite(userId);
    }

    /** The web request being handled is this person asking the AI, or opening the model list. Never throws. */
    public void asked(Long userId) {
        if (userId == null || request() == null) return;
        if (on()) {
            saw(userId);
            askedAt.put(userId, clock.get());
        }
        tellWebsite(userId); // also with every family off: keys issued earlier follow the person from their next question on
    }

    private void tellWebsite(Long userId) {
        if (database == null) return;
        try {
            ask(userId, statement(userId, true), false);
        } catch (RuntimeException e) {
            log.warn("Closed-weight check: the website could not be asked ({})", e.getClass().getSimpleName());
        }
    }

    /** The website has handed out this person's key again, perhaps the same one: what it said before no longer counts. Never throws. */
    void keyIssued(Long userId) {
        if (userId == null || !answers.containsKey(userId)) return;
        try {
            ask(userId, statement(userId, true), true);
        } catch (RuntimeException e) {
            answers.remove(userId);
            log.warn("Closed-weight check: the website could not be asked ({})", e.getClass().getSimpleName());
        }
    }

    /**
     * The countries of a person as the website's {@code X-AWD-Person-Country} wants them: codes joined by commas, or
     * {@link #NOT_KNOWN} as soon as one of them is not known.
     *
     * @param withRequest also the country of the web request being handled, which is this person's
     */
    String statement(Long person, boolean withRequest) {
        Set<String> countries = new TreeSet<>(freshCountries(person));
        HttpServletRequest request = withRequest ? request() : null;
        if (request != null) countries.add(countryOf(request));
        return join(countries);
    }

    /** As {@link #statement}, for a model call or the model list of a firm account: who pays, who asks and the request being handled. */
    String statementForCall() {
        Long user = PlatformAiUserScope.current();
        if (!on() || user == null) return NOT_KNOWN;
        Set<String> countries = new TreeSet<>(freshCountries(user));
        if (countries.isEmpty()) return NOT_KNOWN;
        Long asker = PlatformAiUserScope.asker();
        if (asker != null) {
            List<String> theirs = freshCountries(asker);
            if (theirs.isEmpty()) return NOT_KNOWN;
            countries.addAll(theirs);
        }
        HttpServletRequest request = request();
        if (request != null) countries.add(countryOf(request));
        return join(countries);
    }

    private String join(Set<String> countries) {
        return database == null || countries.isEmpty() || countries.contains(UNKNOWN) ? NOT_KNOWN : String.join(",", countries);
    }

    /**
     * What the website said about one key and one {@link #statement}.
     *
     * @param before   the previous answer to the same question, used until {@code beforeEnds} while a newer one is on its way;
     *                 null if there is none
     * @param families the answer; null when the website could not be asked or refused
     */
    private record Answer(String key, String countries, Instant at, Set<AiRegionPolicy.Family> before, Instant beforeEnds,
                          CompletableFuture<Set<AiRegionPolicy.Family>> families) {
        Set<AiRegionPolicy.Family> now() { return families.getNow(null); }
        boolean due(Instant now) {
            return families.isDone() && !at.plus(now() == null ? FAILED : ANSWER).isAfter(now);
        }
    }

    /**
     * Tells the website the person's countries, so that it sets their key to match, and asks what it allows. Runs in the background;
     * asks again only when the key or the countries changed or the answer is old. One request at a time for each person: an older
     * one can never take effect after a newer one. Null when the person has no key.
     *
     * @param anew ask even if the present answer is recent, and do not use it meanwhile
     */
    private Answer ask(Long user, String countries, boolean anew) {
        String key = keys.fingerprintOrNull(user);
        if (key == null) return null;
        Instant now = clock.get();
        CompletableFuture<Set<AiRegionPolicy.Family>> result = new CompletableFuture<>();
        CompletableFuture<?>[] earlier = {null};
        Answer answer = answers.compute(user, (id, last) -> {
            boolean same = !anew && last != null && last.key().equals(key) && last.countries().equals(countries);
            if (same && !last.due(now)) return last;
            earlier[0] = last == null ? CompletableFuture.completedFuture(null) : last.families();
            return new Answer(key, countries, now, same ? last.now() : null, same ? last.at().plus(KEEP_ANSWER) : null, result);
        });
        if (answer.families() != result) return answer;
        earlier[0].whenCompleteAsync((ignored, error) -> {
            Set<AiRegionPolicy.Family> families = null;
            try {
                if (answers.get(user) == answer) families = keys.alignRegion(user, countries); // else a newer one is waiting
            } catch (RuntimeException e) {
                log.warn("Closed-weight check: no answer from the website ({})", e.getClass().getSimpleName());
            } finally {
                result.complete(families);
            }
        }, pool);
        return answer;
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
        answers.entrySet().removeIf(e -> e.getValue().families().isDone() && (!e.getValue().at().plus(KEEP_ANSWER).isAfter(now)
                || on() && !e.getValue().countries().equals(statement(e.getKey(), false))));
    }

    /** People something is kept about. */
    int kept() { return Math.max(answers.size(), Math.max(seen.size(), askedAt.size())); }

    /** @param listed is this country on the family's list; false for mainland China, Hong Kong, Macau and unknown */
    AiRegionPolicy.Verdict verdict(AiRegionPolicy.Family family, Predicate<String> listed) {
        if (!on(family)) return AiRegionPolicy.Verdict.SWITCH_OFF;
        Long user = PlatformAiUserScope.current();
        if (user == null) return AiRegionPolicy.Verdict.SWITCH_OFF;
        AiRegionPolicy.Verdict here = whereaboutsForCall(user, listed);
        if (here != AiRegionPolicy.Verdict.ALLOWED) return here;
        boolean website = allowedByWebsite(user).contains(family);
        here = whereaboutsForCall(user, listed); // again: the website's answer may have taken a moment
        return here == AiRegionPolicy.Verdict.ALLOWED && !website ? AiRegionPolicy.Verdict.SWITCH_OFF : here;
    }

    /** Who pays, who asks, and the web request being handled. */
    private AiRegionPolicy.Verdict whereaboutsForCall(Long user, Predicate<String> listed) {
        AiRegionPolicy.Verdict person = whereabouts(user, listed);
        Long asker = PlatformAiUserScope.asker();
        if (person == AiRegionPolicy.Verdict.ALLOWED && asker != null) person = whereabouts(asker, listed);
        if (person != AiRegionPolicy.Verdict.ALLOWED) return person;
        HttpServletRequest request = request();
        return request == null || listed.test(countryOf(request)) ? AiRegionPolicy.Verdict.ALLOWED : AiRegionPolicy.Verdict.REGION;
    }

    private AiRegionPolicy.Verdict whereabouts(Long person, Predicate<String> listed) {
        Instant now = clock.get();
        List<String> countries = freshCountries(person);
        if (!countries.stream().allMatch(listed)) return AiRegionPolicy.Verdict.REGION;
        Instant asked = askedAt.get(person);
        return !countries.isEmpty() && asked != null && fresh(asked, now) ? AiRegionPolicy.Verdict.ALLOWED : AiRegionPolicy.Verdict.SWITCH_OFF;
    }

    private List<String> freshCountries(Long person) {
        Instant now = clock.get();
        return seen.getOrDefault(person, Map.of()).entrySet().stream()
                .filter(e -> fresh(e.getValue(), now)).map(Map.Entry::getKey).toList();
    }

    private boolean fresh(Instant at, Instant now) {
        Duration set = Duration.ofHours(Math.max(0, settings.getLifetimeHours()));
        return at.plus(set.compareTo(LONGEST) < 0 ? set : LONGEST).isAfter(now);
    }

    private Set<AiRegionPolicy.Family> allowedByWebsite(Long user) {
        try {
            Answer answer = ask(user, statement(user, false), false);
            if (answer == null) return Set.of();
            if (!answer.families().isDone() && answer.before() != null && answer.beforeEnds().isAfter(clock.get())) return present(user, answer, answer.before());
            long wait = Math.max(0, Duration.between(clock.get(), answer.at().plus(WAIT)).toMillis());
            return present(user, answer, answer.families().get(wait, TimeUnit.MILLISECONDS));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (TimeoutException | ExecutionException | RuntimeException e) {
            log.warn("Closed-weight check: no answer yet ({})", e.getClass().getSimpleName());
        }
        return Set.of();
    }

    /** An answer that was replaced meanwhile no longer counts, and neither does the earlier one it kept. */
    private Set<AiRegionPolicy.Family> present(Long user, Answer answer, Set<AiRegionPolicy.Family> families) {
        return families == null || answers.get(user) != answer ? Set.of() : families;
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
