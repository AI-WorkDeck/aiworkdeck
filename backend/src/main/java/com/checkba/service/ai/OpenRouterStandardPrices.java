// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import com.checkba.config.PlatformIntlProperties;
import com.checkba.service.account.AccountTransport;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * Standard prices of the international platform channel, sent as {@code provider.max_price} so calls are made at the
 * standard price. Same price rule as the website ({@code lib/platform-ai/zero-retention.ts}); change both together.
 *
 * <p>The price of a model is the highest standard-tier price among the providers its requests may use (zero-retention
 * endpoints, {@code platform.intl} only/ignore lists), in USD per million tokens, but never above {@link #CEILINGS}. For
 * some models that is loose: input and output can come from different providers (GLM 5.2). What keeps a request on the
 * standard tier is {@code service_tier}; the ceiling is for dearer endpoints the list does not mark as another tier.
 * The {@code /models} price is not
 * usable here: the providers we are limited to can list above it (DeepSeek V4 Pro does), and a cap below them would
 * refuse every request.
 *
 * <p>By default the prices are those shipped with the app ({@value #BUNDLED}) and nothing is requested. With
 * {@code platform.intl.price-list-refresh} on, the public list is read without a key, once a day, on the first request
 * that needs it. It is kept in memory only: a restart reads it again. While it cannot be read the last one read stays in
 * use, and before the first read the shipped copy. A model that is on neither goes out without a cap
 * (the default dictation model {@code xiaomi/mimo-v2.6-flash} is not on the shipped list).
 *
 * <p>A cap can be out of date when a provider raises its price, so callers ask {@link #afterRefusal}
 * when a capped request is {@link #refusedForPrice}, except for models with a ceiling.
 */
@Service
@Slf4j
public class OpenRouterStandardPrices {

    /** USD per million tokens. */
    public record Price(double prompt, double completion) {}

    /**
     * @param readAt   when it was read; null for the shipped copy
     * @param uncapped models whose price in this list found no provider while the same request without a cap was answered;
     *                 in memory only, and gone with the list
     */
    private record Snapshot(Map<String, Price> prices, Long readAt, Set<String> uncapped) {
        Snapshot(Map<String, Price> prices, Long readAt) { this(prices, readAt, ConcurrentHashMap.newKeySet()); }
    }

    static final String BUNDLED = "ai/openrouter-standard-prices.json";
    /**
     * Upper limit of the cap, whatever the list says. Kimi K3: Fireworks and Together also list US endpoints at 4.5 / 22.5
     * and 3.75 / 18.75 with no service tier; every approved provider's standard price is at most 3.3 / 16.5 (dev-board#2831).
     * Claude Opus 5.5: the default answer model, never charged above the price shown (dev-board#2989).
     * A refused request for a model listed here is not sent again without the cap, see {@link #mayResend}.
     */
    private static final Map<String, Price> CEILINGS = Map.of("moonshotai/kimi-k3", new Price(3.3, 16.5),
            "anthropic/claude-opus-5.5", new Price(4, 20));
    private static final long DAY_MS = 86_400_000;
    /** Between two attempts after a failed read, and between two reads forced by refusals. */
    private static final long RETRY_MS = 600_000;

    private final AccountTransport transport;
    private final String url;
    private final PlatformIntlProperties intl;
    private static final ObjectMapper MAPPER = new ObjectMapper();
    java.util.function.LongSupplier clock = System::currentTimeMillis;
    /** How long a request waits for a read it started; a slower answer still serves the next request. */
    long waitMs = 3_000;
    /** A read is given up after this long: the transport's own timeout ends with the response headers, not the body. */
    long readLimitMs = 10_000;

    private volatile Snapshot current;
    private long nextReadAt = Long.MIN_VALUE;
    private long nextForcedReadAt = Long.MIN_VALUE;
    /** The latest read, possibly under way; guarded by this. */
    private CompletableFuture<Void> reading = CompletableFuture.completedFuture(null);

    public OpenRouterStandardPrices(AccountTransport transport,
            @Value("${ai.model.open-router.base-url:https://openrouter.ai/api/v1}") String openRouterBase,
            PlatformIntlProperties intl) {
        this.transport = transport;
        this.url = openRouterBase.replaceAll("/+$", "") + "/endpoints/zdr";
        this.intl = intl;
        this.current = new Snapshot(bundled(), null);
    }

    /** The cap to send: the model's standard price, or null when it is not known or {@link #resendWorked}. Never throws. */
    public Price of(String modelId) {
        readIfDue();
        if (goesUncapped(modelId)) return null;
        Price price = price(modelId);
        if (price == null) log.info("No standard price known for model {}, sending without a price cap", modelId);
        return price;
    }

    /**
     * Same, but only from a list read within the last day. For callers that cannot send a refused request again (AI PPT
     * runs in another process), where an out-of-date cap would block every call. Always null while the list is not read.
     * A model with a ceiling is capped all the same (dev-board#2831).
     */
    public Price ofToday(String modelId) {
        readIfDue();
        boolean always = modelId != null && ceiling(modelId) != null;
        return !always && (outdated() || goesUncapped(modelId)) ? null : price(modelId);
    }

    /**
     * A request capped at {@code used} was {@link #refusedForPrice}: the cap to send it with once more, null = without
     * one. With {@code price-list-refresh} the list is read again first (at most every ten minutes; requests refused meanwhile wait
     * for the same read). Without it, or when that did not bring another price, the cap is dropped.
     */
    public Price afterRefusal(String modelId, Price used) {
        if (goesUncapped(modelId)) return null;   // capped before another request found out
        if (Objects.equals(price(modelId), used)) await(readAgain());
        Price now = price(modelId);
        if (now != null && !now.equals(used)) {
            log.warn("No provider for model {} at the cap sent: the price list changed, sending once more with the new one", modelId);
            return now;
        }
        log.warn("No provider for model {} at the cap sent, sending once more without a cap", modelId);
        return null;
    }

    /**
     * A request refused at {@code used} was answered when sent again without a cap: that price is too low now, so later
     * requests for the model go out without one until another list is read or the app restarts.
     */
    public void resendWorked(String modelId, Price used) {
        Snapshot list = current;
        if (modelId == null || !Objects.equals(list.prices().get(modelId), used)) return;   // another list by now
        if (list.uncapped().add(key(modelId))) {
            log.warn("Model {} is sent without a price cap from now on: the cap found no provider, the same request without it was answered", modelId);
        }
    }

    private boolean goesUncapped(String modelId) {
        return modelId != null && current.uncapped().contains(key(modelId));
    }

    private static String key(String modelId) {
        return AllowedModels.canonicalModelId(modelId).trim().toLowerCase(java.util.Locale.ROOT);
    }

    /** Why OpenRouter had no endpoint for a request (404). Only {@link #PRICE} is answered by sending it without the cap. */
    enum Refusal { PRICE, PROVIDERS, DATA_POLICY, UNKNOWN }

    private static final String MAX_PRICE = "filter by max price";

    /**
     * Read from the routing step that left no endpoint ({@code error.metadata.failed_routing_step}) and the steps before
     * it that removed some ({@code routing_funnel}; a step that removed none is not listed). The allowed and ignored
     * providers count as the price when the price had removed endpoints before them. A step not known here, provisional
     * providers and an answer that names no step stay {@link Refusal#UNKNOWN}, except for the data policy wording.
     */
    static Refusal refusal(String body) {
        JsonNode metadata = metadata(body);
        String failed = step(metadata.path("failed_routing_step"));
        return switch (failed) {
            case MAX_PRICE -> Refusal.PRICE;
            case "filter by allowed providers", "filter by ignored providers" -> {
                for (JsonNode passed : metadata.path("routing_funnel")) {
                    if (step(passed.path("step")).equals(MAX_PRICE)) yield Refusal.PRICE;
                }
                yield Refusal.PROVIDERS;
            }
            case "filter by data policy" -> Refusal.DATA_POLICY;
            case "" -> LlmErrorClassifier.looksLikeDataPolicyRefusal(body) ? Refusal.DATA_POLICY : Refusal.UNKNOWN;
            default -> Refusal.UNKNOWN;
        };
    }

    /**
     * The price cap is why the request was refused, so it may be sent once more without it. The 503 wording is the
     * documented one; there is no recorded answer to check it against.
     */
    static boolean refusedForPrice(int status, String body) {
        if (status == 404) return refusal(body) == Refusal.PRICE;
        if (status != 503 || body == null) return false;
        String b = body.toLowerCase(java.util.Locale.ROOT);
        return b.contains("no available model provider") || b.contains("routing requirements");
    }

    /**
     * Whether a request refused at {@code cap} is sent once more ({@link #afterRefusal}). Not for a model with a ceiling:
     * without the cap it could reach the dearer endpoints, so it fails like any other request and the failover takes over.
     */
    static boolean mayResend(String modelId, Price cap, int status, String body) {
        return cap != null && ceiling(modelId) == null && refusedForPrice(status, body);
    }

    /** One line per 404 with the name of the failed step as sent, so a renamed step shows; nothing else of the answer. */
    static void logRefusal(String modelId, int status, String body) {
        if (status != 404) return;
        String step = metadata(body).path("failed_routing_step").asText("").replaceAll("[\\p{Cntrl}\\u2028\\u2029]+", " ").trim();
        log.warn("OpenRouter had no endpoint: model={} status={} kind={} step={}", modelId, status, refusal(body),
                step.isEmpty() ? "-" : step.substring(0, Math.min(80, step.length())));
    }

    private static JsonNode metadata(String body) {
        try {
            return MAPPER.readTree(body == null ? "" : body).path("error").path("metadata");
        } catch (java.io.IOException e) {
            return MAPPER.createObjectNode();
        }
    }

    private static String step(JsonNode name) {
        return name.asText("").trim().toLowerCase(java.util.Locale.ROOT);
    }

    /** A model with a ceiling always has a price: the ceiling itself when the list has no usable row for it. */
    private Price price(String modelId) {
        if (modelId == null) return null;
        Price listed = current.prices().get(modelId);
        return listed != null ? listed : ceiling(modelId);
    }

    /** The ceiling of the model, also for its variants ({@code moonshotai/kimi-k3:tee}), or null. */
    private static Price ceiling(String modelId) {
        return modelId == null ? null : CEILINGS.get(key(modelId).split(":", 2)[0]);
    }

    private boolean outdated() {
        Long readAt = current.readAt();
        return readAt == null || clock.getAsLong() - readAt > DAY_MS;
    }

    private void readIfDue() {
        CompletableFuture<Void> read;
        synchronized (this) {
            if (clock.getAsLong() < nextReadAt) return;
            nextReadAt = clock.getAsLong() + RETRY_MS;   // others carry on with the current list meanwhile
            read = read();
        }
        await(read);
    }

    /** The read under way, or a new one unless the last forced one was less than ten minutes ago. */
    private synchronized CompletableFuture<Void> readAgain() {
        if (reading.isDone() && clock.getAsLong() >= nextForcedReadAt) {
            nextForcedReadAt = clock.getAsLong() + RETRY_MS;
            return read();
        }
        return reading;
    }

    /** The only way to the price list. One read at a time. */
    private synchronized CompletableFuture<Void> read() {
        if (intl.isPriceListRefresh() && reading.isDone()) {
            CompletableFuture<Void> read = new CompletableFuture<>();
            Thread thread = new Thread(() -> {
                try { fetch(); } finally { read.complete(null); }
            }, "openrouter-standard-prices");
            thread.setDaemon(true);
            // Done either way, so the next read can start; a thread still waiting for the body is let go.
            read.completeOnTimeout(null, readLimitMs, TimeUnit.MILLISECONDS).thenRun(thread::interrupt);
            thread.start();
            reading = read;
        }
        return reading;
    }

    private void await(CompletableFuture<Void> read) {
        try {
            read.get(waitMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            log.warn("Standard price list not ready: {}", e.getClass().getSimpleName());
        }
    }

    private void fetch() {
        try {
            AccountTransport.Reply reply = transport.send("GET", url, null, null);
            Map<String, Price> read = reply.status() == 200 ? parse(reply.body()) : Map.of();
            if (read.isEmpty()) {
                log.warn("Standard price list unavailable (status={})", reply.status());
                return;
            }
            synchronized (this) {
                current = new Snapshot(read, clock.getAsLong());
                nextReadAt = clock.getAsLong() + DAY_MS;
            }
        } catch (Exception e) {
            log.warn("Standard price list unavailable: {}", e.getClass().getSimpleName());
        }
    }

    private Map<String, Price> bundled() {
        try (java.io.InputStream in = OpenRouterStandardPrices.class.getClassLoader().getResourceAsStream(BUNDLED)) {
            return parse(new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
        } catch (Exception e) {
            log.error("Shipped price list unreadable: {}", e.getClass().getSimpleName());
            return Map.of();
        }
    }

    private Map<String, Price> parse(String json) throws java.io.IOException {
        Map<String, Price> out = new HashMap<>();
        for (JsonNode row : MAPPER.readTree(json).path("data")) {
            String id = row.path("model_id").asText(""), provider = row.path("provider_name").asText("");
            Double prompt = perMillion(row.path("pricing").path("prompt"));
            Double completion = perMillion(row.path("pricing").path("completion"));
            if (id.isBlank() || provider.isBlank() || prompt == null || completion == null) continue;
            List<String> only = intl.only(id);
            if (has(intl.ignore(), provider) || !only.isEmpty() && !has(only, provider)) continue;
            String tier = row.path("service_tier").asText("");
            if ("priority".equals(tier) || "ultrafast".equals(tier)) continue;
            out.merge(id, new Price(prompt, completion), (a, b) -> new Price(
                    Math.max(a.prompt(), b.prompt()), Math.max(a.completion(), b.completion())));
        }
        out.replaceAll((id, p) -> {
            Price max = ceiling(id);
            return max == null ? p : new Price(Math.min(p.prompt(), max.prompt()), Math.min(p.completion(), max.completion()));
        });
        return out;
    }

    private static boolean has(List<String> names, String name) {
        return names.stream().anyMatch(n -> n != null && n.trim().equalsIgnoreCase(name));
    }

    /** Decimal arithmetic: a cap a hair under the listed price would shut that provider out. */
    private static Double perMillion(JsonNode perToken) {
        try {
            BigDecimal n = new BigDecimal(perToken.asText());
            return n.signum() < 0 ? null : n.movePointRight(6).doubleValue();
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
