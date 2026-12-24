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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * Standard prices of the international platform channel, sent as {@code provider.max_price} so calls are made at the
 * standard price. Same rule as the website ({@code lib/platform-ai/zero-retention.ts}); change both together.
 *
 * <p>The price of a model is the highest standard-tier price among the providers its requests may use (zero-retention
 * endpoints, {@code platform.intl} only/ignore lists), in USD per million tokens. The {@code /models} price is not
 * usable here: the providers we are limited to can list above it (DeepSeek V4 Pro does), and a cap below them would
 * refuse every request.
 *
 * <p>The public list is read without a key and kept for five minutes. When it cannot be read the last one is used;
 * with none, or for a model that is not on it, there is no price and the request goes out without a cap.
 */
@Service
@Slf4j
public class OpenRouterStandardPrices {

    /** USD per million tokens. */
    public record Price(double prompt, double completion) {}

    private static final long FRESH_MS = 300_000;
    private static final long RETRY_MS = 60_000;

    private final AccountTransport transport;
    private final String url;
    private final PlatformIntlProperties intl;
    private final ObjectMapper mapper = new ObjectMapper();
    java.util.function.LongSupplier clock = System::currentTimeMillis;
    /** How long a request waits for the list; a slower answer still serves the next request. */
    long waitMs = 3_000;

    private volatile Map<String, Price> prices = Map.of();
    private volatile long nextFetchAt = Long.MIN_VALUE;
    private CompletableFuture<Void> pending;

    public OpenRouterStandardPrices(AccountTransport transport,
            @Value("${ai.model.open-router.base-url:https://openrouter.ai/api/v1}") String openRouterBase,
            PlatformIntlProperties intl) {
        this.transport = transport;
        this.url = openRouterBase.replaceAll("/+$", "") + "/endpoints/zdr";
        this.intl = intl;
    }

    /** The model's standard price, or null when it is not known. Never throws. */
    public Price of(String modelId) {
        CompletableFuture<Void> running = null;
        synchronized (this) {
            if (clock.getAsLong() >= nextFetchAt) {
                if (pending == null || pending.isDone()) {
                    pending = CompletableFuture.runAsync(this::refresh, OpenRouterStandardPrices::startDaemon);
                }
                running = pending;
            }
        }
        if (running != null) {
            try {
                running.get(waitMs, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (Exception e) {
                log.warn("Standard price list not ready: {}", e.getClass().getSimpleName());
            }
        }
        Price price = modelId == null ? null : prices.get(modelId);
        if (price == null) log.info("No standard price known for model {}, sending without a price cap", modelId);
        return price;
    }

    private static void startDaemon(Runnable task) {
        Thread t = new Thread(task, "openrouter-standard-prices");
        t.setDaemon(true);
        t.start();
    }

    private void refresh() {
        long keepMs = RETRY_MS;
        try {
            AccountTransport.Reply reply = transport.send("GET", url, null, null);
            Map<String, Price> read = reply.status() == 200 ? parse(reply.body()) : Map.of();
            if (read.isEmpty()) {
                log.warn("Standard price list unavailable (status={})", reply.status());
            } else {
                prices = read;
                keepMs = FRESH_MS;
            }
        } catch (Exception e) {
            log.warn("Standard price list unavailable: {}", e.getClass().getSimpleName());
        } finally {
            nextFetchAt = clock.getAsLong() + keepMs;
        }
    }

    private Map<String, Price> parse(String json) throws java.io.IOException {
        Map<String, Price> out = new HashMap<>();
        for (JsonNode row : mapper.readTree(json).path("data")) {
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
