// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import com.checkba.service.account.AccountTransport;
import com.checkba.service.site.SiteProfileService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * The models the international platform offers, as the website lists them ({@code GET /api/ai/offered-models}): the ones
 * with a provider our requests may use. The website's own menus use the same check, so both show the same models
 * (dev-board#2286). Only for the international platform channel; the callers in {@link ChatModelFactory} see to that.
 *
 * <p>The request carries no key and nothing about the account. The last list read is kept on disk and stays in use while
 * the website cannot be reached. Without any list nothing is left out here, so a menu is never empty because of it.
 */
@Service
@Slf4j
public class PlatformOfferedModels {

    static final String FILE = "platform-offered-models.json";
    private static final long FRESH_MS = 300_000;
    private static final long RETRY_MS = 60_000;

    /** @param notes model id to hint key, "" for none; @param freshUntil 0 for the copy from disk */
    private record Offered(String url, Map<String, String> notes, long freshUntil) {}

    private final AccountTransport transport;
    private final SiteProfileService site;
    private final Path file;
    private final ObjectMapper mapper = new ObjectMapper();
    java.util.function.LongSupplier clock = System::currentTimeMillis;
    /** How long a caller that needs the answer waits; a slower one still serves the next call. */
    long waitMs = 3_000;
    /** A read is given up after this long: the transport's own timeout ends with the response headers, not the body. */
    long readLimitMs = 10_000;

    private volatile Offered current;
    /** Guarded by this. */
    private String triedUrl;
    private long nextReadAt;
    private CompletableFuture<Void> reading = CompletableFuture.completedFuture(null);

    public PlatformOfferedModels(AccountTransport transport, SiteProfileService site,
                                 @Value("${security.license.dir:${awd.data-dir}}") String stateDir) {
        this.transport = transport;
        this.site = site;
        this.file = Path.of(stateDir, FILE);
        this.current = load();
    }

    /** The website leaves this model out. False while there is no list. No network call. */
    public boolean lacks(String modelId) {
        Offered list = list();
        return list != null && modelId != null && !list.notes().containsKey(AllowedModels.canonicalModelId(modelId));
    }

    /** Same, but only by a list read just now: an older one is not enough to stop a standing assignment. */
    public boolean certainlyLacks(String modelId) {
        await(readIfDue());
        Offered list = list();
        return list != null && list.freshUntil() > clock.getAsLong() && lacks(modelId);
    }

    /** The hint key the website gives for this model (safety_retention), or null. No network call. */
    public String note(String modelId) {
        Offered list = list();
        String note = list == null || modelId == null ? null : list.notes().get(AllowedModels.canonicalModelId(modelId));
        return note == null || note.isEmpty() ? null : note;
    }

    /** Before a menu is made: waits for the website only when there is no list at all. */
    public void refreshForMenu() {
        CompletableFuture<Void> read = readIfDue();
        if (list() == null) await(read);
    }

    /** Read the list again in the background when it is due. */
    public void refreshSoon() { readIfDue(); }

    private String url() { return site.baseUrl().replaceAll("/+$", "") + "/api/ai/offered-models"; }

    /** The list of the site in use now; another site's does not count. */
    private Offered list() {
        Offered list = current;
        return list != null && list.url().equals(url()) ? list : null;
    }

    /** The read under way, or a new one when it is time for one. */
    private synchronized CompletableFuture<Void> readIfDue() {
        String url = url();
        if (!reading.isDone() || url.equals(triedUrl) && clock.getAsLong() < nextReadAt) return reading;
        triedUrl = url;
        nextReadAt = clock.getAsLong() + RETRY_MS;
        CompletableFuture<Void> read = new CompletableFuture<>();
        Thread thread = new Thread(() -> {
            try { fetch(url); } finally { read.complete(null); }
        }, "platform-offered-models");
        thread.setDaemon(true);
        // Done either way, so the next read can start; a thread still waiting for the body is let go.
        read.completeOnTimeout(null, readLimitMs, TimeUnit.MILLISECONDS).thenRun(thread::interrupt);
        thread.start();
        return reading = read;
    }

    private void await(CompletableFuture<Void> read) {
        try {
            read.get(waitMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            log.warn("List of offered models not ready: {}", e.getClass().getSimpleName());
        }
    }

    private void fetch(String url) {
        try {
            AccountTransport.Reply reply = transport.send("GET", url, null, null);
            Map<String, String> notes = reply.status() == 200 ? parse(mapper.readTree(reply.body())) : Map.of();
            if (notes.isEmpty()) {
                log.warn("List of offered models unavailable (status={})", reply.status());
                return;
            }
            synchronized (this) {
                if (!url.equals(triedUrl)) return;   // the site changed meanwhile and its list is on the way
                current = new Offered(url, notes, clock.getAsLong() + FRESH_MS);
                nextReadAt = clock.getAsLong() + FRESH_MS;
                save(url, reply.body());
            }
        } catch (Exception e) {
            log.warn("List of offered models unavailable: {}", e.getClass().getSimpleName());
        }
    }

    private static Map<String, String> parse(JsonNode body) {
        Map<String, String> notes = new HashMap<>();
        for (JsonNode row : body.path("models")) {
            String id = row.path("id").asText("");
            if (!id.isBlank()) notes.put(id, row.path("note").asText(""));
        }
        return Map.copyOf(notes);
    }

    private Offered load() {
        try {
            if (!Files.exists(file)) return null;
            JsonNode saved = mapper.readTree(Files.readAllBytes(file));
            Map<String, String> notes = parse(saved.path("list"));
            return notes.isEmpty() ? null : new Offered(saved.path("url").asText(""), notes, 0);
        } catch (Exception e) {
            log.warn("Saved list of offered models unreadable: {}", e.getClass().getSimpleName());
            return null;
        }
    }

    private void save(String url, String body) {
        try {
            Files.createDirectories(file.getParent());
            Path part = file.resolveSibling(FILE + ".tmp");
            Files.write(part, mapper.writeValueAsBytes(Map.of("url", url, "list", mapper.readTree(body))));
            Files.move(part, file, StandardCopyOption.REPLACE_EXISTING);
        } catch (Exception e) {
            log.warn("List of offered models not saved: {}", e.getClass().getSimpleName());
        }
    }
}
