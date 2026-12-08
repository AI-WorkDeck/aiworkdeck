// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.event.EventListener;
import org.springframework.data.repository.Repository;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * Desktop repositories bootstrap LAZY (S2b ask 2, dev-board#2075): initializing all 138 Spring Data repositories
 * on main before readiness cost ~1.3–1.5 s of every cold start. Right after ready this initializes the rest on one
 * background thread, so query parsing still happens before the lawyer's first actions, and a broken repository is
 * logged as an error at startup instead of surfacing on first use. CI keeps the hard check
 * (DesktopContextSmokeTest initializes every repository).
 */
@Component
// awd.repository-warmup.enabled=false only for DesktopRepositoryWarmupRaceTest, which needs repositories still cold.
@ConditionalOnExpression("'${spring.data.jpa.repositories.bootstrap-mode:default}' == 'lazy' and ${awd.repository-warmup.enabled:true}")
public class RepositoryWarmup {
    private static final Logger log = LoggerFactory.getLogger(RepositoryWarmup.class);
    private final ConfigurableApplicationContext context;

    public RepositoryWarmup(ConfigurableApplicationContext context) { this.context = context; }

    @EventListener(ApplicationReadyEvent.class)
    public void onReady() {
        Thread thread = new Thread(() -> {
            long start = System.nanoTime();
            List<String> failed = warmAll(context);
            long ms = (System.nanoTime() - start) / 1_000_000;
            if (failed.isEmpty()) log.info("Repositories initialized in the background in {} ms", ms);
            else log.error("Repositories failed to initialize: {}", failed);
        }, "awd-repo-warmup");
        thread.setDaemon(true);
        thread.setPriority(Thread.MIN_PRIORITY);
        thread.start();
    }

    /** Initializes every repository bean; returns the names that failed. */
    public static List<String> warmAll(ConfigurableApplicationContext context) {
        List<String> failed = new ArrayList<>();
        for (String name : context.getBeanNamesForType(Repository.class, true, true)) {
            if (!context.isActive()) break; // shutting down: nothing left to warm
            try { context.getBean(name); }
            catch (RuntimeException e) {
                failed.add(name);
                log.error("Repository {} failed to initialize", name, e);
            }
        }
        return failed;
    }
}
