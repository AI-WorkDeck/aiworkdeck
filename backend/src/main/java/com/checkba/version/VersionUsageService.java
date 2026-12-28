// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.version;

import com.checkba.service.ProjectService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Disk space used by the version history of a user's projects, counted in the background (dev-board#2792). */
@Slf4j
@Service
public class VersionUsageService {

    /** {@code upTo}: some stored files may share their space with the project file, so the real use can be lower. */
    public record ProjectUsage(long id, String name, long bytes, boolean upTo) {}

    /** {@code counted} is false until the first count has finished; {@code incomplete}: something could not be read;
     *  {@code approximate}: the system gives no exact size, see {@link ProjectRepoService#diskUsageIsEstimate}. */
    public record Usage(boolean counting, boolean counted, boolean incomplete, long totalBytes, boolean upTo,
                        boolean approximate, List<ProjectUsage> projects) {
        private Usage withCounting(boolean value) {
            return new Usage(value, counted, incomplete, totalBytes, upTo, approximate, projects);
        }
    }

    private static final Usage NOT_COUNTED = new Usage(false, false, false, 0, false, false, List.of());

    private final ProjectService projects;
    private final ProjectRepoService repos;
    private final Map<Long, Usage> latest = new ConcurrentHashMap<>();

    public VersionUsageService(ProjectService projects, ProjectRepoService repos) {
        this.projects = projects;
        this.repos = repos;
    }

    /** Returns at once with the last result. {@code refresh} starts a new count unless one is already running. */
    public Usage usage(long userId, boolean refresh) {
        if (!refresh) return latest.getOrDefault(userId, NOT_COUNTED);
        boolean[] start = {false};
        Usage now = latest.compute(userId, (id, last) -> {
            if (last != null && last.counting()) return last;
            start[0] = true;
            return (last == null ? NOT_COUNTED : last).withCounting(true);
        });
        if (start[0]) {
            Thread worker = new Thread(() -> latest.put(userId, count(userId)), "version-usage");
            worker.setDaemon(true);
            worker.setPriority(Thread.MIN_PRIORITY);
            worker.start();
        }
        return now;
    }

    private Usage count(long userId) {
        List<ProjectUsage> found = new ArrayList<>();
        boolean incomplete = false;
        try {
            for (var project : projects.getUserProjects(userId)) {
                try {
                    long bytes = repos.diskUsageBytes(project.getId());
                    if (bytes > 0) found.add(new ProjectUsage(project.getId(), project.getName(), bytes,
                            repos.objects().hasClones(project.getId())));
                } catch (Exception e) {
                    incomplete = true;
                    log.warn("Version history size could not be read: project={}", project.getId(), e);
                }
            }
        } catch (RuntimeException e) {
            incomplete = true;
            log.warn("Version history sizes could not be counted", e);
        }
        found.sort(Comparator.comparingLong(ProjectUsage::bytes).reversed());
        return new Usage(false, true, incomplete, found.stream().mapToLong(ProjectUsage::bytes).sum(),
                found.stream().anyMatch(ProjectUsage::upTo), repos.diskUsageIsEstimate(), List.copyOf(found));
    }
}
