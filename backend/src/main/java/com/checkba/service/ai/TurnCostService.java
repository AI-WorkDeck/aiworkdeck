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
        return remember(tag, asked, account, resolved.bailian() ? domesticCharged(tag, resolved) : intlCharged(tag));
    }

    /** Recent Usage (dev-board#2632): ask for a turn's charge again and keep the answer. */
    public void readTurnCharge(Long userId, String tag) {
        PlatformAiKeyService.Resolved resolved = channel.resolveFor(userId);
        if (resolved == null || resolved.apiKey() == null || resolved.apiKey().isBlank()) return;
        LocalDateTime asked = LocalDateTime.now();
        String account = accountService.billingAccountOrNull();
        remember(tag, asked, account, resolved.bailian() ? domesticCharged(tag, resolved) : intlCharged(tag));
    }

    /**
     * Keeps what the website said about a turn for Recent Usage: the amount, or that the turn is not finished. No answer
     * (network, unknown turn) changes nothing. A failure here never affects the caller.
     */
    private Map<String, Object> remember(String tag, LocalDateTime asked, String account, Map<String, Object> answer) {
        PlatformTurnChargeRepository store = charges;
        boolean answered = Boolean.TRUE.equals(answer.get("available"));
        boolean unfinished = answer == INCOMPLETE || answered && number(answer, "pending") != 0;
        if (store == null || !unfinished && (!answered || number(answer, "calls") == 0)) return answer;
        inStore(() -> { keep(store, tag, asked, account, answer, unfinished); return null; });
        return answer;
    }

    /**
     * All reads and writes of the table go through one thread: one after the other, and never on a request's own
     * persistence context, which would hand back the row as it was when the request first read it.
     */
    private final java.util.concurrent.ExecutorService storeThread = new java.util.concurrent.ThreadPoolExecutor(1, 1, 0,
            java.util.concurrent.TimeUnit.SECONDS, new java.util.concurrent.ArrayBlockingQueue<>(1000), r -> {
        Thread t = new Thread(r, "platform-turn-charge");
        t.setDaemon(true);
        return t;
    });

    private <T> T inStore(java.util.concurrent.Callable<T> work) {
        java.util.concurrent.Future<T> job = null;
        try {
            job = storeThread.submit(work);
            return job.get(5, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            log.debug("[TurnCost] charge table: {}", e.toString());
        }
        if (job != null) job.cancel(false);   // not started yet: do not let it pile up
        return null;
    }

    private static void keep(PlatformTurnChargeRepository store, String tag, LocalDateTime asked, String account,
                             Map<String, Object> answer, boolean unfinished) {
        PlatformTurnCharge before = store.findById(tag).orElse(null);
        // An answer that was asked for earlier but arrives later says nothing new
        if (before != null && before.getCheckedAt().isAfter(asked)) return;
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
        if (before != null) {
            charge.setKnownCalls(before.getKnownCalls());
            charge.setStartedAt(before.getStartedAt());
        }
        store.save(charge);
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
     * Reporting does not change what the user pays (website PR 267): both ways charge cost × margin exactly and share
     * one remainder. After a restart the ids are gone, but how many calls there were is stored ({@code knownCalls}).
     */
    private Map<String, Object> intlCharged(String tag) {
        java.util.List<String> ids = TurnGenerations.idsFor(tag);
        int known = Math.max(ids.size(), knownCalls(tag));
        if (known == 0) return unavailable();
        if (TurnGenerations.incomplete(tag)) return INCOMPLETE;
        AccountService.ConnectionSnapshot payer = payers.get(tag);
        if (payer != null && !accountService.isCurrentConnection(payer)) return unavailable();
        AccountService.ConnectionSnapshot conn = payer != null ? payer : accountService.connectionSnapshot();
        if (conn == null || conn.key() == null || conn.key().isBlank() || conn.baseUrl() == null) return unavailable();
        String root = conn.baseUrl().replaceAll("/+$", "");
        try {
            int status = post(tag, ids, conn);
            if (status == 429 || status >= 500) return settling(known, tag);   // try again on the next poll
            if (status != 200) return unavailable();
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
            if (calls < 0) return unavailable();
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("available", true);
            out.put("currency", "USD");
            out.put("micros", data.path("micros").asLong());
            out.put("cents", data.path("cents").asLong(0));
            out.put("calls", calls);
            out.put("pending", data.path("pending").asInt(0) + Math.max(0, known - calls) + PlatformTurnScope.openWork(tag));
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

    /** Sends the ids the site does not have yet; 200 when it has all of them, else the status that stopped it. */
    private int post(String tag, java.util.List<String> ids, AccountService.ConnectionSnapshot conn)
            throws java.io.IOException, InterruptedException {
        java.util.Set<String> done = reported.computeIfAbsent(tag, k -> java.util.Collections.synchronizedSet(new java.util.HashSet<>()));
        java.util.List<String> todo = ids.stream().filter(id -> !done.contains(id)).toList();
        for (int i = 0; i < todo.size(); i += REPORT_BATCH) {
            java.util.List<String> batch = todo.subList(i, Math.min(todo.size(), i + REPORT_BATCH));
            String payload = json.writeValueAsString(Map.of("turnTag", tag, "ids", batch));
            HttpRequest request = HttpRequest.newBuilder(URI.create(conn.baseUrl().replaceAll("/+$", "") + "/api/account/ai/v1/generations"))
                    .timeout(Duration.ofSeconds(8)).header("Authorization", "Bearer " + conn.key())
                    .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(payload)).build();
            int status = http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
            if (status != 202 && status != 200) return status;
            done.addAll(batch);
        }
        return 200;
    }

    // ---- report every platform call, not only those of a turn whose footer is on screen (dev-board#2632) ----

    /** After the call; then after a failed try. The website stops looking for a call after 15 minutes. */
    private long[] reportDelaysMs = {3_000, 30_000, 120_000, 300_000, 600_000};
    private static final Duration SETTLEMENT_OFF = Duration.ofHours(1);
    /** The connection that pays for a tag's calls: they are never reported to another account. */
    private final Map<String, AccountService.ConnectionSnapshot> payers = java.util.Collections.synchronizedMap(
            new java.util.LinkedHashMap<>(64, 0.75f, true) {
                @Override protected boolean removeEldestEntry(Map.Entry<String, AccountService.ConnectionSnapshot> eldest) { return size() > 5000; }
            });
    /** Platform key fingerprint to the account it was obtained for. */
    private final Map<String, String> keyOwners = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Set<String> waiting = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private volatile LocalDateTime offUntil;
    private final java.util.concurrent.ScheduledExecutorService reporter = java.util.concurrent.Executors.newScheduledThreadPool(2, r -> {
        Thread t = new Thread(r, "platform-call-report");
        t.setDaemon(true);
        return t;
    });
    /** Jobs waiting at any time; beyond it a call is not reported, stays an estimate, and the website charges it anyway. */
    static final int MAX_JOBS = 2000;
    private final java.util.concurrent.atomic.AtomicInteger jobs = new java.util.concurrent.atomic.AtomicInteger();

    private boolean later(Runnable job, long ms) {
        if (jobs.incrementAndGet() > MAX_JOBS) {
            jobs.decrementAndGet();
            return false;
        }
        try {
            reporter.schedule(() -> {
                jobs.decrementAndGet();
                job.run();
            }, ms, java.util.concurrent.TimeUnit.MILLISECONDS);
            return true;
        } catch (java.util.concurrent.RejectedExecutionException shuttingDown) {
            jobs.decrementAndGet();
            return false;
        }
    }

    private String accountName(AccountService.ConnectionSnapshot conn) {
        if (conn == null || conn.key() == null || conn.key().isBlank()) return null;
        String account = accountService.billingAccountOrNull();
        return account != null ? account : conn.fingerprint();
    }

    private final TurnGenerations.Listener onCall = new TurnGenerations.Listener() {
        @Override public void keyObtained(String apiKey) {
            String account = accountName(accountService.connectionSnapshot());
            if (account != null) keyOwners.putIfAbsent(PlatformAiKeyCipher.fingerprint(apiKey), account);
        }

        @Override public Object payerNow(String apiKey) {
            AccountService.ConnectionSnapshot conn = accountService.connectionSnapshot();
            String account = accountName(conn);
            // A model can outlive an account change (long turns keep it), so its key says whose it is
            return account != null && apiKey != null && account.equals(keyOwners.get(PlatformAiKeyCipher.fingerprint(apiKey))) ? conn : null;
        }

        @Override public boolean paidBy(String tag, Object payer) {
            AccountService.ConnectionSnapshot first = payers.putIfAbsent(tag, (AccountService.ConnectionSnapshot) payer);
            return first == null || first.equals(payer);
        }

        @Override public void onPlatformCall(String tag) {
            TurnCostService.this.onPlatformCall(tag);
        }
    };

    @jakarta.annotation.PostConstruct
    void startReporting() {
        TurnGenerations.listener = onCall;
    }

    @jakarta.annotation.PreDestroy
    void stopReporting() {
        if (TurnGenerations.listener == onCall) TurnGenerations.listener = null;
        reporter.shutdownNow();
        storeThread.shutdownNow();
    }

    void setReportDelaysForTest(long... ms) {
        this.reportDelaysMs = ms;
    }

    /** Calls that could not be counted in the table yet; the next job counts them. */
    private final java.util.Queue<String> uncounted = new java.util.concurrent.LinkedBlockingQueue<>(5000);

    private void onPlatformCall(String tag) {
        boolean queued = later(() -> {
            for (int i = uncounted.size(); i > 0; i--) {
                String earlier = uncounted.poll();
                if (earlier == null || !countCall(earlier)) break;
            }
            countCall(tag);
            if (waiting.add(tag)) reportLater(tag, 0);
        }, 0);
        if (!queued) {
            TurnGenerations.markIncomplete(tag);
            uncounted.offer(tag);
        }
    }

    private void reportLater(String tag, int attempt) {
        boolean queued = later(() -> {
            waiting.remove(tag);   // calls from here on schedule their own report
            AccountService.ConnectionSnapshot conn = payers.get(tag);
            if (conn == null || !accountService.isCurrentConnection(conn)) return;
            if (offUntil != null && LocalDateTime.now().isBefore(offUntil)) return;
            int status;
            try {
                status = post(tag, TurnGenerations.idsFor(tag), conn);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (Exception e) {
                log.debug("[TurnCost] report failed: {}", e.toString());
                status = 503;
            }
            if (status == 404) offUntil = LocalDateTime.now().plus(SETTLEMENT_OFF);
            if (status == 200) readLater(tag, 0);
            if ((status == 429 || status >= 500) && attempt + 1 < reportDelaysMs.length && waiting.add(tag)) reportLater(tag, attempt + 1);
        }, reportDelaysMs[attempt]);
        if (!queued) waiting.remove(tag);
    }

    /** The website has the price of a reported call after about 5 to 60 seconds, sometimes after minutes. */
    private long[] readDelaysMs = {20_000, 60_000, 180_000, 600_000};
    private final Map<String, Long> newestRead = new java.util.concurrent.ConcurrentHashMap<>();

    /** Reads the charge without anyone looking, so that Recent Usage has it when it is opened. */
    private void readLater(String tag, int attempt) {
        long mine = System.nanoTime();
        newestRead.put(tag, mine);   // a later report of the same turn starts over
        boolean queued = later(() -> {
            if (!Long.valueOf(mine).equals(newestRead.get(tag))) return;
            newestRead.remove(tag, mine);
            AccountService.ConnectionSnapshot conn = payers.get(tag);
            if (conn == null || !accountService.isCurrentConnection(conn)) return;
            LocalDateTime asked = LocalDateTime.now();
            Map<String, Object> answer = remember(tag, asked, accountService.billingAccountOrNull(), intlCharged(tag));
            boolean done = answer == INCOMPLETE || Boolean.TRUE.equals(answer.get("available")) && number(answer, "pending") == 0;
            if (!done && attempt + 1 < readDelaysMs.length) readLater(tag, attempt + 1);
        }, readDelaysMs[attempt]);
        if (!queued) newestRead.remove(tag, mine);
    }

    void setReadDelaysForTest(long... ms) {
        this.readDelaysMs = ms;
    }

    private boolean countCall(String tag) {
        PlatformTurnChargeRepository store = charges;
        if (store == null) return true;
        String account = accountService.billingAccountOrNull();
        AccountService.ConnectionSnapshot payer = payers.get(tag);
        boolean known = payer != null && accountService.isCurrentConnection(payer);
        PlatformTurnCharge saved = inStore(() -> {
            PlatformTurnCharge charge = store.findById(tag).orElse(null);
            if (charge == null) {
                charge = new PlatformTurnCharge();
                charge.setTurnTag(tag);
                charge.setBilledTo(known ? account : null);
                charge.setMicros(0L);
                charge.setNonWalletMicros(0L);
                charge.setCurrency("USD");
                charge.setCalls(0);
                charge.setPartial(false);
                charge.setCheckedAt(LocalDateTime.now());
                charge.setStartedAt(charge.getCheckedAt());
            }
            charge.setSettled(false);   // whatever was read before does not contain this call
            charge.setKnownCalls(charge.getKnownCalls() + 1);
            return store.save(charge);
        });
        if (saved == null) {
            TurnGenerations.markIncomplete(tag);
            uncounted.offer(tag);
        }
        return saved != null;
    }

    private int knownCalls(String tag) {
        PlatformTurnChargeRepository store = charges;
        Integer known = store == null ? null : inStore(() -> store.findById(tag).map(PlatformTurnCharge::getKnownCalls).orElse(0));
        return known == null ? 0 : known;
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
