// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.account;

import com.checkba.config.DesktopMode;
import com.checkba.repository.AccountDeletionJobRepository;
import com.checkba.service.site.SiteProfileService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;

/**
 * Ends a finished closure once no backup can bring the person's data back, and thirty days later removes who it was
 * (dev-board#2715). Which backups exist is read from a list the operations side writes, with when each was taken and when
 * it goes: {@code {"listedAt", "complete", "backups": [{"name", "takenAt", "expiresAt"}]}}. Without a complete and
 * recent list nothing is decided.
 */
@Service
public class AccountClosureRetention {
    static final Duration KEPT_AFTER_LAST_BACKUP = Duration.ofDays(30), LIST_VALID = Duration.ofDays(7);
    private static final String COMPLETED = "COMPLETED";
    private static final Logger log = LoggerFactory.getLogger(AccountClosureRetention.class);

    private final AccountDeletionExecutionProperties properties;
    private final AccountDeletionJobRepository jobs;
    private final AccountClosureRegister register;
    private final AccountClosureLedger ledger;
    private final ObjectMapper json;
    private final TransactionTemplate transaction;
    private final boolean desktop;
    private final String site;
    @Value("${account.sign-in-changes.reader:cloud}")
    private String instance;

    AccountClosureRetention(AccountDeletionExecutionProperties properties, AccountDeletionJobRepository jobs, AccountClosureRegister register, AccountClosureLedger ledger,
                            ObjectMapper json, PlatformTransactionManager transactions, Environment environment, SiteProfileService site) {
        this.properties = properties;
        this.jobs = jobs;
        this.register = register;
        this.ledger = ledger;
        this.json = json;
        this.transaction = new TransactionTemplate(transactions);
        this.desktop = DesktopMode.isDesktop(environment);
        this.site = site.statisticsSite();
    }

    @Scheduled(fixedDelay = 3_600_000, initialDelay = 300_000)
    public void run() { run(Instant.now()); }

    void run(Instant now) {
        String file = properties.getBackupList();
        if (desktop || file == null || file.isBlank()) return;
        try {
            JsonNode list = json.readTree(Path.of(file).toFile());
            Instant listed = AccountClosureLedger.instant(list.path("listedAt"));
            if (listed == null || !list.path("complete").asBoolean() || !list.path("backups").isArray()
                    || Duration.between(listed, now).abs().compareTo(LIST_VALID) > 0) {
                log.warn("The list of backups is incomplete or more than {} days old; no closure is ended", LIST_VALID.toDays());
                return;
            }
            for (String id : jobs.finished(site, instance)) if (transaction.execute(status -> isDue(id, listed, list.path("backups"), now))) {
                // The file first: a row still here only means this is done once more.
                ledger.forget(id);
                transaction.executeWithoutResult(status -> jobs.deleteById(id));
            }
        } catch (IOException | RuntimeException e) {
            log.warn("The list of backups can't be used; closures are ended later: {}", e.getClass().getSimpleName());
        }
    }

    /** Brings the two dates up to the list. Whether the register no longer needs to know who this was. */
    private boolean isDue(String id, Instant listed, JsonNode backups, Instant now) {
        var job = jobs.lockById(id).orElseThrow();
        ObjectNode checkpoint = register.read(job.getCheckpointJson());
        Instant done = AccountClosureLedger.instant(checkpoint.path("onlineDoneAt"));
        if (done == null || listed.isBefore(done)) return false;
        boolean covered = false, open = false;
        Instant last = null;
        for (JsonNode backup : backups) {
            Instant taken = AccountClosureLedger.instant(backup.path("takenAt")), expires = AccountClosureLedger.instant(backup.path("expiresAt"));
            if (taken != null && taken.isAfter(done)) continue;
            covered = true;
            if (expires == null) open = true;
            else if (last == null || expires.isAfter(last)) last = expires;
        }
        if (open) last = null;
        else if (!covered) last = job.getLastCoveredBackupExpiresAt() == null ? done : job.getLastCoveredBackupExpiresAt();
        job.setLastCoveredBackupExpiresAt(last);
        job.setIdentityRemovalDueAt(last == null ? null : last.plus(KEPT_AFTER_LAST_BACKUP));
        if (covered || last.isAfter(now)) return false;
        job.setStatus(COMPLETED);
        return !job.getIdentityRemovalDueAt().isAfter(now);
    }
}
