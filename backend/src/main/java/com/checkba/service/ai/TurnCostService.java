// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.model.entity.PlatformTurnCharge;
import com.checkba.repository.PlatformTurnChargeRepository;
import com.checkba.service.account.AccountService;
import com.checkba.service.telemetry.InstallIdentityService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Q24：一轮对话在国内站平台通道上的实扣金额。
 *
 * <p>本轮每次网关请求都带了 {@code X-AWD-Turn}（{@link InstallIdentityService#turnTag}），官网按标记汇总
 * 已结算请求的金额。这里用同一把账户运行凭据（awdai_）去问，渲染层既拿不到凭据也拿不到标记。
 * 国际平台通道（D36）：把本轮 OpenRouter 生成 id 报给官网，再取官网按次结算的实扣金额；从不显示厂商价。
 * 查不全或不可用一律回 {@code available:false}，前端保留「查看用量」。
 */
@Service
@Slf4j
public class TurnCostService {

    private static final java.util.regex.Pattern RUN_ID = java.util.regex.Pattern.compile("^[A-Za-z0-9-]{8,64}$");

    private final PlatformAiChannel channel;
    private final AccountService accountService;
    private final InstallIdentityService installIdentity;
    private final ObjectMapper json;
    // HTTP/1.1 like HttpAccountTransport: the JDK default HTTP_2 sends an h2c upgrade to plain-http sites, which a
    // Node/Next server answers with no bytes ("header parser received no bytes"), so local site stacks always failed.
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER).build();

    public TurnCostService(PlatformAiChannel channel, AccountService accountService,
                           InstallIdentityService installIdentity, ObjectMapper json) {
        this.channel = channel;
        this.accountService = accountService;
        this.installIdentity = installIdentity;
        this.json = json;
    }

    private PlatformTurnChargeRepository charges;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setCharges(PlatformTurnChargeRepository charges) {
        this.charges = charges;
    }

    /** 不可用（不是国内站平台通道、官网没有这个端点、网络失败）时回 {@code available:false}。 */
    public Map<String, Object> turnCost(Long userId, String conversationId, String runId) {
        if (runId == null || !RUN_ID.matcher(runId).matches()) return unavailable();
        PlatformAiKeyService.Resolved resolved = channel.resolveFor(userId);
        if (resolved == null || resolved.apiKey() == null || resolved.apiKey().isBlank()) return unavailable();
        String tag = installIdentity.turnTag(conversationId, runId);
        if (tag == null) return unavailable();
        // Intl (D36): only the site's charged amount (W21-post), never the provider price (Q24 rev 3).
        LocalDateTime asked = LocalDateTime.now();
        String account = accountService.billingAccountOrNull();
        return remember(tag, asked, account, resolved.bailian() ? domesticCharged(tag, resolved) : intlCharged(tag, true));
    }

    /**
     * Recent Usage (dev-board#2632): read a turn's charge again and keep it when it is complete. Read-only: an intl
     * turn whose ids were not all reported stays with the website's cumulative charge, and is an estimate here.
     */
    public void readTurnCharge(Long userId, String tag) {
        PlatformAiKeyService.Resolved resolved = channel.resolveFor(userId);
        if (resolved == null || resolved.apiKey() == null || resolved.apiKey().isBlank()) return;
        LocalDateTime asked = LocalDateTime.now();
        String account = accountService.billingAccountOrNull();
        remember(tag, asked, account, resolved.bailian() ? domesticCharged(tag, resolved) : intlCharged(tag, false));
    }

    /**
     * Keeps what the website said about a turn for Recent Usage: the amount, or that the turn is not finished. No answer
     * (network, unknown turn) changes nothing. A failure here never affects the caller.
     */
    private synchronized Map<String, Object> remember(String tag, LocalDateTime asked, String account, Map<String, Object> answer) {
        PlatformTurnChargeRepository store = charges;
        boolean answered = Boolean.TRUE.equals(answer.get("available"));
        boolean unfinished = answer == INCOMPLETE || answered && number(answer, "pending") != 0;
        if (store == null || !unfinished && (!answered || number(answer, "calls") == 0)) return answer;
        try {
            PlatformTurnCharge before = store.findById(tag).orElse(null);
            // An answer that was asked for earlier but arrives later says nothing new
            if (before != null && before.getCheckedAt().isAfter(asked)) return answer;
            long cents = number(answer, "cents");
            long subscription = number(answer, "subscriptionCents");
            long bqt = number(answer, "bqtCents");
            PlatformTurnCharge charge = new PlatformTurnCharge();
            charge.setTurnTag(tag);
            charge.setBilledTo(account);
            charge.setSettled(!unfinished);
            charge.setMicros(answer.get("micros") != null ? number(answer, "micros") : cents * 10_000L);
            charge.setNonWalletMicros((subscription + bqt) * 10_000L);
            charge.setCurrency("CNY".equals(answer.get("currency")) ? "CNY" : "USD");
            charge.setCalls((int) number(answer, "calls"));
            charge.setPaidBy(cents > 0 && subscription == cents ? "subscription" : cents > 0 && bqt == cents ? "bqt" : null);
            // The marker behind excludesPresentation is only in memory: a restart must not clear what is already known
            charge.setPartial(Boolean.TRUE.equals(answer.get("excludesPresentation")) || PlatformTurnScope.hadUntaggedSpend(tag)
                    || before != null && Boolean.TRUE.equals(before.getPartial()));
            charge.setCheckedAt(asked);
            store.save(charge);
        } catch (RuntimeException e) {
            log.debug("[TurnCost] charge not kept: {}", e.toString());
        }
        return answer;
    }

    private static long number(Map<String, Object> answer, String key) {
        return answer.get(key) instanceof Number n ? n.longValue() : 0L;
    }

    private Map<String, Object> domesticCharged(String tag, PlatformAiKeyService.Resolved resolved) {
        if (!resolved.apiKey().startsWith("awdai_")) return unavailable();
        String base = accountService.platformAiBaseUrl();
        if (base == null || !base.endsWith("/v1")) return unavailable();
        String url = base.substring(0, base.length() - "/v1".length()) + "/turn-cost?tag="
                + URLEncoder.encode(tag, StandardCharsets.UTF_8);
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(8))
                    .header("Authorization", "Bearer " + resolved.apiKey())
                    .header("Accept", "application/json").GET().build();
            HttpResponse<InputStream> response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
            byte[] body;
            try (InputStream in = response.body()) { body = in.readNBytes(16 * 1024); }
            if (response.statusCode() != 200) return unavailable();
            JsonNode root = json.readTree(body);
            JsonNode data = root == null ? null : root.path("data");
            if (root == null || root.path("code").asInt(-1) != 0 || data == null || !data.isObject()) return unavailable();
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("available", true);
            out.put("cents", data.path("cents").asLong(0));
            out.put("currency", "USD".equals(data.path("currency").asText()) ? "USD" : "CNY");
            out.put("calls", data.path("calls").asInt(0));
            out.put("pending", data.path("pending").asInt(0) + PlatformTurnScope.openWork(tag));
            out.put("subscriptionCents", data.path("subscriptionCents").asLong(0));
            out.put("walletCents", data.path("walletCents").asLong(0));
            out.put("bqtCents", data.path("bqtCents").asLong(0));
            // 这一轮还有带不上标记的平台调用（演示文稿生成），金额只是其余部分
            out.put("excludesPresentation", PlatformTurnScope.hadUntaggedSpend(tag));
            return out;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return unavailable();
        } catch (Exception e) {
            log.debug("[TurnCost] lookup failed: {}", e.toString());
            return unavailable();
        }
    }

    /** D36: ids already accepted by the site, per turn tag (bounded; a lost entry only means one idempotent re-post). */
    private final Map<String, java.util.Set<String>> reported = java.util.Collections.synchronizedMap(
            new java.util.LinkedHashMap<>(64, 0.75f, true) {
                @Override protected boolean removeEldestEntry(Map.Entry<String, java.util.Set<String>> eldest) { return size() > 1000; }
            });
    static final int REPORT_BATCH = 50;

    /**
     * D36 intl: report this turn's OpenRouter generation ids to the site (POST /api/account/ai/v1/generations, ≤50 per
     * request, idempotent; account key as Bearer, ids and tag never reach the renderer), then read the site's charge
     * (GET /api/account/ai/turn-cost). Shown only when every id we hold is settled: pending 0, rejected 0, calls equal.
     * Reporting happens on each footer poll so post-turn calls (suggestion, memory summary) are included; anything
     * never reported is charged by the site's aggregate backstop. 404 = per-request settlement off → 「查看用量」.
     *
     * @param report false: ask only, and only when every id is already reported (reporting changes how a turn is charged)
     */
    private Map<String, Object> intlCharged(String tag, boolean report) {
        java.util.List<String> ids = TurnGenerations.idsFor(tag);
        if (ids.isEmpty()) return unavailable();
        if (TurnGenerations.incomplete(tag)) return INCOMPLETE;
        AccountService.ConnectionSnapshot conn = accountService.connectionSnapshot();
        if (conn == null || conn.key() == null || conn.key().isBlank() || conn.baseUrl() == null) return unavailable();
        String root = conn.baseUrl().replaceAll("/+$", "");
        try {
            java.util.Set<String> done = reported.computeIfAbsent(tag, k -> java.util.Collections.synchronizedSet(new java.util.HashSet<>()));
            java.util.List<String> todo = ids.stream().filter(id -> !done.contains(id)).toList();
            if (!report && !todo.isEmpty()) return INCOMPLETE;
            for (int i = 0; i < todo.size(); i += REPORT_BATCH) {
                java.util.List<String> batch = todo.subList(i, Math.min(todo.size(), i + REPORT_BATCH));
                String payload = json.writeValueAsString(Map.of("turnTag", tag, "ids", batch));
                HttpRequest request = HttpRequest.newBuilder(URI.create(root + "/api/account/ai/v1/generations"))
                        .timeout(Duration.ofSeconds(8)).header("Authorization", "Bearer " + conn.key())
                        .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(payload)).build();
                int status = http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
                if (status == 404) return unavailable();
                if (status == 202 || status == 200) { done.addAll(batch); continue; }
                if (status == 429 || status >= 500) return settling(ids.size(), tag);   // try again on the next poll
                return unavailable();
            }
            HttpRequest request = HttpRequest.newBuilder(URI.create(root + "/api/account/ai/turn-cost?tag="
                            + URLEncoder.encode(tag, StandardCharsets.UTF_8)))
                    .timeout(Duration.ofSeconds(8)).header("Authorization", "Bearer " + conn.key())
                    .header("Accept", "application/json").GET().build();
            HttpResponse<InputStream> response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
            byte[] body;
            try (InputStream in = response.body()) { body = in.readNBytes(16 * 1024); }
            if (response.statusCode() != 200) return unavailable();
            JsonNode node = json.readTree(body);
            JsonNode data = node == null ? null : node.path("data");
            if (node == null || node.path("code").asInt(-1) != 0 || data == null || !data.isObject()
                    || !"USD".equals(data.path("currency").asText()) || !data.path("micros").canConvertToLong()) return unavailable();
            int calls = data.path("calls").asInt(-1);
            if (data.path("rejected").asInt(0) > 0) return INCOMPLETE;
            if (calls < 0 || calls > ids.size()) return unavailable();
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("available", true);
            out.put("currency", "USD");
            out.put("micros", data.path("micros").asLong());
            out.put("cents", data.path("cents").asLong(0));
            out.put("calls", calls);
            out.put("pending", data.path("pending").asInt(0) + (ids.size() - calls) + PlatformTurnScope.openWork(tag));
            out.put("subscriptionCents", data.path("subscriptionCents").asLong(0));
            out.put("walletCents", data.path("walletCents").asLong(0));
            out.put("excludesPresentation", PlatformTurnScope.hadUntaggedSpend(tag));
            return out;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return unavailable();
        } catch (Exception e) {
            log.debug("[TurnCost] intl lookup failed: {}", e.toString());
            return unavailable();
        }
    }

    private static Map<String, Object> settling(int calls, String tag) {
        return Map.of("available", true, "currency", "USD", "micros", 0L, "cents", 0L, "calls", 0,
                "pending", calls + PlatformTurnScope.openWork(tag));
    }

    /** Same as {@link #unavailable()} for the caller; also says that the website has no exact amount for the whole turn. */
    private static final Map<String, Object> INCOMPLETE =
            java.util.Collections.unmodifiableMap(new LinkedHashMap<>(Map.of("available", false)));

    private static Map<String, Object> unavailable() {
        return Map.of("available", false);
    }
}
