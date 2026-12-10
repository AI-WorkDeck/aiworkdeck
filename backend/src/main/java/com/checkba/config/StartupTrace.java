// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.boot.context.metrics.buffering.BufferingApplicationStartup;
import org.springframework.boot.context.metrics.buffering.StartupTimeline;
import org.springframework.context.ApplicationListener;
import org.springframework.core.metrics.StartupStep;

import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.StreamSupport;

/**
 * Opt-in startup step trace (S2b, dev-board#2075): with AWD_STARTUP_TRACE=1 Spring records every startup step
 * and the slowest ones are logged once the application is ready, so cold-start work is measured, not guessed.
 * Off by default: no recording, no listener.
 */
public final class StartupTrace implements ApplicationListener<ApplicationReadyEvent> {
    static final String ENV = "AWD_STARTUP_TRACE";
    static final int TOP = 40;
    private static final Logger log = LoggerFactory.getLogger(StartupTrace.class);
    private final BufferingApplicationStartup startup;

    StartupTrace(BufferingApplicationStartup startup) { this.startup = startup; }

    public static void configure(SpringApplication application) {
        if (!"1".equals(System.getenv(ENV))) return;
        var startup = new BufferingApplicationStartup(50_000);
        application.setApplicationStartup(startup);
        application.addListeners(new StartupTrace(startup));
    }

    @Override public void onApplicationEvent(ApplicationReadyEvent event) {
        StartupTimeline timeline = startup.drainBufferedTimeline();
        log.info("Startup trace: {} steps, slowest {}:\n{}\nTotals by step name (nested steps overlap):\n{}",
                timeline.getEvents().size(), TOP, format(timeline.getEvents(), TOP), totals(timeline.getEvents(), 15));
    }

    static String format(List<StartupTimeline.TimelineEvent> events, int top) {
        return events.stream()
                .sorted(Comparator.comparing(StartupTimeline.TimelineEvent::getDuration).reversed())
                .limit(top)
                .map(e -> String.format("%6d ms  +%6d ms  %s%s", e.getDuration().toMillis(),
                        Duration.between(events.get(0).getStartTime(), e.getStartTime()).toMillis(),
                        e.getStartupStep().getName(), tags(e.getStartupStep())))
                .collect(Collectors.joining("\n"));
    }

    static String totals(List<StartupTimeline.TimelineEvent> events, int top) {
        return events.stream()
                .collect(Collectors.groupingBy(e -> e.getStartupStep().getName(),
                        Collectors.summarizingLong(e -> e.getDuration().toMillis())))
                .entrySet().stream()
                .sorted(Comparator.comparingLong((java.util.Map.Entry<String, java.util.LongSummaryStatistics> e) -> e.getValue().getSum()).reversed())
                .limit(top)
                .map(e -> String.format("%6d ms  x%-5d %s", e.getValue().getSum(), e.getValue().getCount(), e.getKey()))
                .collect(Collectors.joining("\n"));
    }

    private static String tags(StartupStep step) {
        String tags = StreamSupport.stream(step.getTags().spliterator(), false)
                .map(t -> t.getKey() + "=" + t.getValue()).collect(Collectors.joining(" "));
        return tags.isEmpty() ? "" : " [" + tags + "]";
    }
}
