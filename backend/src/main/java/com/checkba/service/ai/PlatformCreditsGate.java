// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.service.LangText;
import com.checkba.service.account.AccountException;
import com.checkba.service.account.AccountRequired;
import com.checkba.service.account.AccountService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.function.LongSupplier;

/**
 * Cloud spending requires a connected account and a confirmed positive balance.
 *
 * <p>QA N1 (rc-0.94.0): re-checking the balance synchronously on every send after a minute made
 * ~4 in 10 sends fail whenever the website answered slowly. Sends no longer wait on it: a positive
 * balance confirmed for this account lets the send go at once and, after a minute, is re-checked in
 * the background (one at a time). Spending is still bounded on the provider side (the website syncs
 * the runtime key's limit to the account's credits; the cn gateway refuses {@code no_credits}).
 * The last confirmed balance is saved per account ({@code platform-credits.json} in the state dir),
 * so the first send after an app start does not wait either. Only an unknown (never confirmed for
 * this account) or zero balance is checked before spending, with one retry on a network failure.
 */
@Service
public class PlatformCreditsGate {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(PlatformCreditsGate.class);
    private static final long FRESH_MS = 60_000L;
    private static final com.fasterxml.jackson.databind.ObjectMapper JSON = new com.fasterxml.jackson.databind.ObjectMapper();
    private final AccountService accountService;
    private final PlatformAiChannel channel;
    private final LongSupplier clock;
    private final Executor background;
    private Long creditsCents;
    private long checkedAt;
    private String checkedOwner;
    private boolean refreshing;
    private final Path stateFile;
    private boolean loaded;

    @Autowired
    public PlatformCreditsGate(AccountService accountService, PlatformAiChannel channel,
                               @Value("${security.license.dir:${awd.data-dir}}") String stateDir) {
        this(accountService, channel, System::currentTimeMillis, PlatformCreditsGate::daemon,
                Path.of(stateDir, "platform-credits.json"));
    }

    /** Not persisted (tests and callers without a state dir). */
    public PlatformCreditsGate(AccountService accountService, PlatformAiChannel channel) {
        this(accountService, channel, System::currentTimeMillis, PlatformCreditsGate::daemon, null);
    }

    PlatformCreditsGate(AccountService accountService, PlatformAiChannel channel, LongSupplier clock, Executor background) {
        this(accountService, channel, clock, background, null);
    }

    PlatformCreditsGate(AccountService accountService, PlatformAiChannel channel, LongSupplier clock, Executor background,
                        Path stateFile) {
        this.accountService = accountService;
        this.channel = channel;
        this.clock = clock;
        this.background = background;
        this.stateFile = stateFile;
    }

    private static void daemon(Runnable task) {
        Thread t = new Thread(task, "credits-refresh");
        t.setDaemon(true);
        t.start();
    }

    public synchronized void ensureCredits(Long userId) {
        // Per-user server keys carry their own enforced quota; never query the machine account for them.
        if (!channel.usesMachineKey(userId)) return;
        String owner = accountService.accountFingerprintOrNull();
        if (owner == null) {
            throw AccountRequired.exception(AccountRequired.REASON_PLATFORM_AI,
                    LangText.of("请登录后使用云端 AI", "Sign in to use cloud AI"));
        }
        if (!loaded) {
            loaded = true;
            loadSaved();
        }
        long age = clock.getAsLong() - checkedAt;
        boolean confirmed = owner.equals(checkedOwner) && creditsCents != null && creditsCents > 0;
        if (confirmed) {
            if (age >= FRESH_MS) refreshInBackground(owner);
            return;
        }
        // Unknown, zero or other-account balances are checked before spending.
        // Do not cache zero as a pass: a completed top-up must work on the next attempt.
        reset();
        long credits;
        try {
            credits = fetchCredits();
        } catch (AccountException e) {
            if (e.getKind() != AccountException.Kind.NETWORK) throw e;
            credits = fetchCredits(); // one retry: the website is sometimes slow, not down
        }
        // A concurrent account switch must not reuse the previous account's balance.
        if (!owner.equals(accountService.accountFingerprintOrNull())) {
            throw AccountRequired.exception(AccountRequired.REASON_PLATFORM_AI,
                    LangText.of("账户已切换，请重试", "The account changed. Please try again"));
        }
        record(owner, credits);
        if (creditsCents <= 0L) {
            throw new AccountException(AccountException.Kind.CONFLICT,
                    com.checkba.service.account.TopUp.text("creditsUsedUp", "账户 Credits 余额不足，充值后即可继续使用", "Your Credits balance is insufficient. Top up to continue"),
                    "no_credits");
        }
    }

    private long fetchCredits() {
        Map<String, Object> quota = accountService.fetchAiUsage();
        Object credits = quota == null ? null : quota.get("creditsCents");
        if (!(credits instanceof Number number)) {
            throw new AccountException(AccountException.Kind.NETWORK,
                    LangText.of("暂时无法确认账户余额，请稍后重试", "Unable to verify your balance. Please try again shortly"));
        }
        return number.longValue();
    }

    private void record(String owner, long credits) {
        creditsCents = credits;
        checkedOwner = owner;
        checkedAt = clock.getAsLong();
        if (stateFile == null) return;
        try {
            Files.createDirectories(stateFile.getParent());
            Files.write(stateFile, JSON.writeValueAsBytes(Map.of("owner", owner, "creditsCents", credits, "checkedAt", checkedAt)));
            AccountService.restrictPermissions(stateFile);
        } catch (Exception e) {
            log.debug("Saving the confirmed balance failed (still used in memory): {}", e.toString());
        }
    }

    /** The owner check in {@link #ensureCredits} decides whether a saved value applies. */
    private void loadSaved() {
        if (stateFile == null || !Files.isRegularFile(stateFile)) return;
        try {
            Map<?, ?> saved = JSON.readValue(stateFile.toFile(), Map.class);
            if (saved.get("owner") instanceof String owner && saved.get("creditsCents") instanceof Number credits
                    && saved.get("checkedAt") instanceof Number at) {
                checkedOwner = owner;
                creditsCents = credits.longValue();
                checkedAt = at.longValue();
            }
        } catch (Exception e) {
            log.debug("Ignoring an unreadable saved balance: {}", e.toString());
        }
    }

    private void refreshInBackground(String owner) {
        if (refreshing) return;
        refreshing = true;
        background.execute(() -> {
            try {
                long credits = fetchCredits();
                synchronized (this) {
                    // Only for the account it was started for, and only if nothing newer was recorded.
                    if (owner.equals(checkedOwner) && owner.equals(accountService.accountFingerprintOrNull())) {
                        record(owner, credits);
                    }
                }
            } catch (RuntimeException e) {
                log.debug("Background balance refresh failed; keeping the confirmed balance: {}", e.toString());
            } finally {
                synchronized (this) { refreshing = false; }
            }
        });
    }

    public synchronized void reset() {
        creditsCents = null;
        checkedAt = 0L;
        checkedOwner = null;
    }
}
