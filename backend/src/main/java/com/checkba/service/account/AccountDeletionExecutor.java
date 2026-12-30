// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.account;

import com.checkba.config.DesktopMode;
import com.checkba.model.entity.AccountDeletionJob;
import com.checkba.repository.AccountDeletionJobRepository;
import com.checkba.repository.ProjectCleanupRepository;
import com.checkba.service.ProjectService;
import com.checkba.service.ProjectService.ClosureDeletion;
import com.checkba.service.site.SiteProfileService;
import com.checkba.storage.ProjectStoreQuarantine;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * Removes what a closed account left behind on a server, step by step from its register row (dev-board#2715).
 *
 * <p>Every step can be repeated. A finished step is noted in the row's checkpoint and not run again; one that is still
 * waiting for something keeps the row RUNNING; one that fails makes it BLOCKED, is tried again every minute, and does not
 * hold up the others. ONLINE_DONE means everything here is gone; NEEDS_REVIEW that a person has to decide on what is
 * left, which is never deleted from here.
 *
 * <p>Does nothing unless {@code account.deletion.execution-enabled} is set and the closures
 * are also written down outside the database ({@link AccountClosureLedger}), and never on the desktop.
 */
@Service
public class AccountDeletionExecutor {
    /** Requests that were already running when the account was closed end within this time (as in ProjectCleanupService). */
    static final Duration SETTLING = Duration.ofMinutes(10);
    static final String RUNNING = "RUNNING", BLOCKED = "BLOCKED", NEEDS_REVIEW = "NEEDS_REVIEW", ONLINE_DONE = "ONLINE_DONE";
    private static final Logger log = LoggerFactory.getLogger(AccountDeletionExecutor.class);

    /** One part of the work. Returns false while it has to wait for something else. */
    private interface Step { boolean run(AccountDeletionJob job); }

    private final AccountDeletionExecutionProperties properties;
    private final AccountDeletionJobRepository jobs;
    private final AccountClosureRegister register;
    private final AccountClosureLedger ledger;
    private final ProjectService projects;
    private final AccountPersonalData personal;
    private final ProjectStoreQuarantine quarantine;
    private final ProjectCleanupRepository cleanups;
    private final TransactionTemplate transaction;
    private final boolean desktop;
    private final String site;
    @Value("${account.sign-in-changes.reader:cloud}")
    private String instance;
    private final Map<String, Step> steps = new LinkedHashMap<>();
    private final Map<String, Integer> failures = new ConcurrentHashMap<>();
    private String lastProblem;

    public AccountDeletionExecutor(AccountDeletionExecutionProperties properties, AccountDeletionJobRepository jobs, AccountClosureRegister register, AccountClosureLedger ledger,
                                   ProjectService projects, ProjectStoreQuarantine quarantine, ProjectCleanupRepository cleanups,
                                   AccountPersonalData personal, AccountSharedData shared, AccountLeftoverData leftovers, PlatformTransactionManager transactions, Environment environment, SiteProfileService site) {
        this.properties = properties;
        this.jobs = jobs;
        this.register = register;
        this.ledger = ledger;
        this.projects = projects;
        this.personal = personal;
        this.quarantine = quarantine;
        this.cleanups = cleanups;
        this.transaction = new TransactionTemplate(transactions);
        this.desktop = DesktopMode.isDesktop(environment);
        this.site = site.statisticsSite();
        steps.put("personal files", personal::deleteFiles);
        steps.put("personal rows", personal::deleteRows);
        steps.put("own conversations", shared::deleteOwnConversations);
        steps.put("access", shared::endAccess);
        steps.put("accounts", shared::keepOnlyAccounts);
        steps.put("memory", leftovers::deleteMemory);
        // Its conversations tell which memories of a shared project are this person's.
        steps.put("shared content", job -> isDone(job, "memory") && shared.leaveSharedContent(job));
        steps.put("feedback", leftovers::deleteFeedback);
        steps.put("settings", leftovers::deleteSettings);
        steps.put("projects", this::deleteProjects);
        // Backup rows still name what the backup cleanup deletes one by one.
        steps.put("stored objects", job -> isDone(job, "personal files") && isDone(job, "personal rows") && personal.deleteObjects(job));
        steps.put("recording uploads", job -> {
            if (!isDone(job, "projects")) return false;
            personal.deleteRecordingUploads(job);
            return true;
        });
    }

    @Scheduled(fixedDelay = 60_000, initialDelay = 60_000)
    public void run() { run(Instant.now()); }

    synchronized void run(Instant now) {
        if (desktop || !properties.isExecutionEnabled() || !writtenDown()) return;
        for (String id : jobs.executable(site, instance, now.minus(SETTLING))) {
            try {
                work(id);
            } catch (RuntimeException e) {
                failed(id, "register", e);
            }
        }
    }

    /** A copy of the database put back later would not know what was removed, so that has to be on record outside it first. */
    private boolean writtenDown() {
        String problem = null;
        try {
            if (!ledger.sync()) problem = "account.deletion.ledger-file is not set";
        } catch (RuntimeException e) {
            problem = e.toString();
        }
        if (problem != null && !problem.equals(lastProblem)) log.error("Nothing is removed for closed accounts: {}", problem);
        lastProblem = problem;
        return problem == null;
    }

    private void work(String id) {
        ledger.begin(id);
        update(id, job -> job.setStatus(RUNNING));
        boolean waiting = false;
        String failure = null;
        for (Map.Entry<String, Step> step : steps.entrySet()) {
            AccountDeletionJob job = jobs.findById(id).orElseThrow();
            if (isDone(job, step.getKey())) continue;
            try {
                if (step.getValue().run(job)) {
                    update(id, row -> note(row, checkpoint -> checkpoint.withArray("done").add(step.getKey())));
                    failures.remove(id + step.getKey());
                } else {
                    waiting = true;
                }
            } catch (RuntimeException e) {
                failure = e.getClass().getSimpleName();
                failed(id, step.getKey(), e);
            }
        }
        String kind = failure == null || failure.length() <= 64 ? failure : failure.substring(0, 64);
        String status = kind != null ? BLOCKED : waiting ? RUNNING : needsReview(jobs.findById(id).orElseThrow()) ? NEEDS_REVIEW : ONLINE_DONE;
        update(id, job -> {
            job.setStatus(status);
            job.setFailureKind(kind);
            // Backups made up to here may still hold this person's data.
            if (ONLINE_DONE.equals(status)) note(job, checkpoint -> {
                if (!checkpoint.has("onlineDoneAt")) checkpoint.put("onlineDoneAt", Instant.now().toString());
            });
        });
    }

    private boolean isDone(AccountDeletionJob job, String step) {
        for (JsonNode done : register.read(job.getCheckpointJson()).path("done")) if (step.equals(done.asText())) return true;
        return false;
    }

    private boolean needsReview(AccountDeletionJob job) {
        JsonNode checkpoint = register.read(job.getCheckpointJson());
        if (!checkpoint.path("left").isEmpty()) return true;
        for (JsonNode project : checkpoint.path("projects"))
            if ("REVIEW".equals(project.path("outcome").asText()) || !project.path("left").isEmpty()) return true;
        return false;
    }

    /** Only the kind of error: its text may carry a name or a path. */
    private void failed(String job, String step, RuntimeException e) {
        int times = failures.merge(job + step, 1, Integer::sum);
        if (Integer.bitCount(times) == 1)
            log.warn("Part of an account deletion failed and will be tried again: job={}, step={}, attempts={}, {}", job, step, times, e.getClass().getSimpleName());
    }

    private void update(String id, Consumer<AccountDeletionJob> change) {
        transaction.executeWithoutResult(status -> change.accept(jobs.lockById(id).orElseThrow()));
    }

    private void note(AccountDeletionJob job, Consumer<ObjectNode> change) {
        ObjectNode checkpoint = register.read(job.getCheckpointJson());
        change.accept(checkpoint);
        job.setCheckpointJson(checkpoint.toString());
    }

    // ---------- projects ----------

    /** The projects decided as this person's alone. Each is checked again; one that no longer is goes to review instead. */
    private boolean deleteProjects(AccountDeletionJob job) {
        // Both still need to know which project something was in.
        if (!isDone(job, "own conversations") || !isDone(job, "accounts")) return false;
        boolean all = true;
        RuntimeException failure = null;
        for (JsonNode project : register.read(job.getCheckpointJson()).path("projects")) {
            if (!"DELETE".equals(project.path("outcome").asText())) continue;
            long id = project.path("id").asLong();
            try {
                personal.forgetRecognisedText(id);
                transaction.executeWithoutResult(status -> deleteProject(job.getId(), job.getUserId(), id, project.path("uid").asText(null)));
                // The row stays until the files are gone and the time for late writes has passed.
                all &= !cleanups.existsById(id);
            } catch (RuntimeException e) {
                failure = e;
            }
        }
        if (failure != null) throw failure;
        return all;
    }

    private void deleteProject(String jobId, Long owner, long id, String uid) {
        AccountDeletionJob job = jobs.lockById(jobId).orElseThrow();
        List<Long> recordings = personal.recordings(id);
        ClosureDeletion result = quarantine.leftoversRemain(id) ? new ClosureDeletion(false, List.of())
                : projects.deleteForClosedAccount(id, owner, uid, () -> !register.hasTraces(id, owner));
        if (result.done() && result.left().isEmpty() && recordings.isEmpty()) return;
        note(job, checkpoint -> checkpoint.path("projects").forEach(entry -> {
            if (entry.path("id").asLong() != id) return;
            if (!result.done()) ((ObjectNode) entry).put("outcome", "REVIEW");
            else if (!recordings.isEmpty()) recordings.forEach(((ObjectNode) entry).putArray("recordings")::add);
            ArrayNode left = result.left().isEmpty() ? null : ((ObjectNode) entry).putArray("left");
            result.left().forEach(path -> left.add(path));
        }));
    }
}
