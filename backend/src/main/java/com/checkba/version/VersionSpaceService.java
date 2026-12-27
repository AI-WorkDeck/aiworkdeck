// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.version;

import com.checkba.service.ProjectService;
import com.checkba.version.objects.LocalVersionObjectStore.ObjectRef;
import com.checkba.version.objects.VersionObjectSharing;
import com.checkba.version.objects.VersionObjectSharing.Baseline;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * "Free Up Space" in Settings (dev-board#2792). A large file that has not changed since it was saved is on the disk
 * twice: as the project file and as a stored version. This lets the two share their space. No version is removed and
 * no version number changes; a stored version that differs from the project file is never touched.
 *
 * <p>One project at a time: write down what the history contains, replace, find all of it again by reading it, and
 * only then delete the old copies. If anything is missing, all old copies go back. After an interruption the next
 * start does the check again; it never deletes because of an earlier result.
 */
@Slf4j
@Service
public class VersionSpaceService {

    public enum Phase { IDLE, CHECKING, CHECKED, RELEASING, DONE }

    /** DAMAGED: files that were unreadable before we started. SKIPPED: files left as they were. */
    public enum ProblemKind { UNREAD, DAMAGED, SKIPPED, RESTORED, UNFINISHED }

    public record ProjectSpace(long id, String name, long bytes) {}

    public record Problem(long id, String name, ProblemKind kind, int count) {}

    /**
     * {@code bytes}: what can be freed (CHECKED), or what was handled (RELEASING, DONE).
     * {@code position} of {@code total}: the project being worked on.
     */
    public record Space(boolean available, Phase phase, boolean stopping, int position, int total, long bytes,
                        List<ProjectSpace> projects, List<Problem> problems) {}

    record Candidate(ObjectRef object, Path file) {}

    record Outcome(long bytes, List<Problem> problems) {}

    private static final class Job {
        Phase phase = Phase.IDLE;
        boolean stop;
        int position, total;
        long bytes;
        List<ProjectSpace> projects = List.of();
        List<Problem> problems = new ArrayList<>();
        Map<Long, List<Candidate>> candidates = new LinkedHashMap<>();

        boolean running() { return phase == Phase.CHECKING || phase == Phase.RELEASING; }
    }

    private final ProjectService projects;
    private final ProjectRepoService repos;
    private final VersionObjectSharing sharing;
    private final Map<Long, Job> jobs = new ConcurrentHashMap<>();
    /** What the check at the start of the app found, until the next run on that project. */
    private final Map<Long, ProblemKind> recovered = new ConcurrentHashMap<>();
    /** One thread: never two projects, and never a new run during the check at the start of the app. */
    private final ExecutorService worker = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "version-space");
        thread.setDaemon(true);
        thread.setPriority(Thread.MIN_PRIORITY);
        return thread;
    });

    public VersionSpaceService(ProjectService projects, ProjectRepoService repos, WorkSessionService sessions) {
        this.projects = projects;
        this.repos = repos;
        this.sharing = new VersionObjectSharing(repos.objects(), sessions::runLocked);
    }

    VersionObjectSharing sharing() { return sharing; }

    @EventListener(ApplicationReadyEvent.class)
    public void finishInterruptedRuns() {
        worker.execute(() -> {
            try {
                for (long projectId : repos.objects().projectIds()) recover(projectId);
            } catch (IOException | RuntimeException e) {
                log.warn("Interrupted space sharing could not be looked up", e);
            }
        });
    }

    public Space status(long userId) {
        Job job = jobs.computeIfAbsent(userId, id -> new Job());
        synchronized (job) { if (job.running()) return view(job, true, job.problems); }
        boolean available = false;
        Set<Problem> problems = new LinkedHashSet<>();
        for (var project : projects.getUserProjects(userId)) {
            available |= available(project.getId());
            var kind = recovered.get(project.getId());
            if (kind != null) problems.add(new Problem(project.getId(), project.getName(), kind, 0));
        }
        synchronized (job) {
            problems.addAll(job.problems);
            return view(job, available, problems);
        }
    }

    /** Reads only. Finds project files whose content is also stored as a version of its own. */
    public Space check(long userId) {
        Job job = jobs.computeIfAbsent(userId, id -> new Job());
        synchronized (job) {
            if (!job.running()) {
                start(job, Phase.CHECKING);
                job.candidates.clear();
                worker.execute(() -> runCheck(userId, job));
            }
            return view(job, true, job.problems);
        }
    }

    /** Works on what the last check found, and on nothing else. */
    public Space release(long userId) {
        Job job = jobs.computeIfAbsent(userId, id -> new Job());
        synchronized (job) {
            if (job.phase == Phase.CHECKED && job.bytes > 0) {
                start(job, Phase.RELEASING);
                worker.execute(() -> runRelease(userId, job));
            }
            return view(job, true, job.problems);
        }
    }

    /** The project being worked on is still brought to an end, so that nothing is left half done. */
    public Space stop(long userId) {
        Job job = jobs.computeIfAbsent(userId, id -> new Job());
        synchronized (job) {
            if (job.running()) job.stop = true;
        }
        return status(userId);
    }

    private static void start(Job job, Phase phase) {
        job.phase = phase;
        job.stop = false;
        job.position = 0;
        job.total = 0;
        job.bytes = 0;
        job.projects = List.of();
        job.problems = new ArrayList<>();
    }

    private static Space view(Job job, boolean available, java.util.Collection<Problem> problems) {
        return new Space(available, job.phase, job.running() && job.stop, job.position, job.total, job.bytes,
                job.projects, List.copyOf(problems));
    }

    private static boolean stopped(Job job) { synchronized (job) { return job.stop; } }

    private void runCheck(long userId, Job job) {
        List<ProjectSpace> found = new ArrayList<>();
        Phase end = Phase.IDLE;
        try {
            var list = projects.getUserProjects(userId).stream().filter(p -> available(p.getId())).toList();
            synchronized (job) { job.total = list.size(); }
            for (var project : list) {
                if (stopped(job)) return;
                synchronized (job) { job.position++; }
                try {
                    var candidates = candidates(project.getId(), () -> stopped(job));
                    long bytes = candidates.stream().mapToLong(c -> c.object().size()).sum();
                    if (bytes == 0) continue;
                    found.add(new ProjectSpace(project.getId(), project.getName(), bytes));
                    job.candidates.put(project.getId(), candidates);
                } catch (IOException | RuntimeException e) {
                    log.warn("Version space could not be checked: project={}", project.getId(), e);
                    synchronized (job) { job.problems.add(new Problem(project.getId(), project.getName(), ProblemKind.UNREAD, 0)); }
                }
            }
            if (!stopped(job)) end = Phase.CHECKED;
        } catch (RuntimeException e) {
            log.warn("Version space could not be checked", e);
        } finally {
            synchronized (job) {
                job.phase = end;
                if (end == Phase.CHECKED) {
                    found.sort(java.util.Comparator.comparingLong(ProjectSpace::bytes).reversed());
                    job.projects = List.copyOf(found);
                    job.bytes = found.stream().mapToLong(ProjectSpace::bytes).sum();
                }
            }
        }
    }

    private void runRelease(long userId, Job job) {
        try {
            var list = projects.getUserProjects(userId).stream().filter(p -> job.candidates.containsKey(p.getId())).toList();
            synchronized (job) { job.total = list.size(); }
            for (var project : list) {
                if (stopped(job)) return;
                synchronized (job) { job.position++; }
                Outcome outcome = releaseProject(project.getId(), project.getName(), job.candidates.get(project.getId()),
                        () -> stopped(job));
                synchronized (job) {
                    job.bytes += outcome.bytes();
                    job.problems.addAll(outcome.problems());
                }
            }
        } catch (RuntimeException e) {
            log.warn("Freeing version space stopped", e);
        } finally {
            synchronized (job) { job.phase = Phase.DONE; }
            job.candidates.clear();
        }
    }

    private boolean available(long projectId) {
        try {
            return repos.isInitialized(projectId) && sharing.canShare(projectId, repos.workTree(projectId));
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    List<Candidate> candidates(long projectId, java.util.function.BooleanSupplier stop) throws IOException {
        Map<ObjectRef, Path> found = new LinkedHashMap<>();
        Set<ObjectRef> objects = new HashSet<>(repos.objects().list(projectId)), shared = new HashSet<>();
        Set<Long> sizes = new HashSet<>();
        for (ObjectRef object : objects) if (object.size() > 0) sizes.add(object.size());
        if (sizes.isEmpty()) return List.of();
        for (Path file : repos.projectFiles(projectId)) {
            if (stop.getAsBoolean()) break;
            try {
                if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || !sizes.contains(Files.size(file))
                        || !repos.isLocalFile(file)) continue;
                ObjectRef content;
                try (InputStream in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
                    content = com.checkba.version.objects.LocalVersionObjectStore.fingerprint(in);
                }
                if (!objects.contains(content)) continue;
                if (sharing.isShared(projectId, content, file)) shared.add(content);
                else found.putIfAbsent(content, file);
            } catch (java.nio.file.NoSuchFileException gone) {
                // deleted or renamed while we were looking
            }
        }
        found.keySet().removeAll(shared);
        return found.entrySet().stream().map(e -> new Candidate(e.getKey(), e.getValue())).toList();
    }

    Outcome releaseProject(long projectId, String name, List<Candidate> candidates, java.util.function.BooleanSupplier stop) {
        List<Problem> problems = new ArrayList<>();
        try {
            if (sharing.pending(projectId)) recover(projectId);
            if (sharing.pending(projectId)) return outcome(projectId, name, ProblemKind.UNFINISHED);
            recovered.remove(projectId);

            Baseline baseline = readBaseline(projectId);
            int damaged = 0;
            for (var object : baseline.objects().entrySet()) {
                if (!object.getValue() && !repos.declaredLocalOnly(projectId, object.getKey())) damaged++;
            }
            if (damaged > 0) problems.add(new Problem(projectId, name, ProblemKind.DAMAGED, damaged));

            sharing.begin(projectId, baseline);
            Map<String, Path> replaced = new LinkedHashMap<>();
            long bytes = 0;
            int skipped = 0;
            for (Candidate candidate : candidates) {
                if (stop.getAsBoolean()) break;
                if (Boolean.FALSE.equals(baseline.objects().get(candidate.object()))) continue;   // counted as damaged
                boolean done = false;
                try {
                    done = baseline.objects().containsKey(candidate.object()) && repos.isLocalFile(candidate.file())
                            && sharing.replace(projectId, candidate.object(), candidate.file());
                } catch (VersionObjectSharing.HistoryGone e) {
                    throw e;
                } catch (IOException e) {
                    log.warn("Version object was not shared: project={}", projectId, e);
                }
                if (!done) { skipped++; continue; }
                replaced.put(candidate.object().sha256(), candidate.file());
                bytes += candidate.object().size();
            }
            if (skipped > 0) problems.add(new Problem(projectId, name, ProblemKind.SKIPPED, skipped));

            if (sharing.kept(projectId).isEmpty()) {
                sharing.finish(projectId);
            } else if (everythingIsThere(projectId, baseline)) {
                sharing.deleteKept(projectId, replaced);
            } else {
                bytes = 0;
                problems.add(new Problem(projectId, name,
                        sharing.putBack(projectId) ? ProblemKind.RESTORED : ProblemKind.UNFINISHED, 0));
            }
            return new Outcome(bytes, problems);
        } catch (VersionObjectSharing.HistoryGone e) {
            return new Outcome(0, List.of());
        } catch (IOException | RuntimeException e) {
            log.warn("Version space was not freed completely: project={}", projectId, e);
            return outcome(projectId, name, sharing.pending(projectId) ? ProblemKind.UNFINISHED : ProblemKind.UNREAD);
        }
    }

    private static Outcome outcome(long projectId, String name, ProblemKind kind) {
        return new Outcome(0, List.of(new Problem(projectId, name, kind, 0)));
    }

    /** Everything stored counts, also what no version points to: its old copy will be deleted as well. */
    private Baseline readBaseline(long projectId) throws IOException {
        List<String> tips = repos.historyTips(projectId);
        Set<ObjectRef> objects = new LinkedHashSet<>(repos.objectPointersFrom(projectId, tips));
        objects.addAll(repos.objects().list(projectId));
        Map<ObjectRef, Boolean> state = new LinkedHashMap<>();
        for (ObjectRef object : objects) state.put(object, intact(projectId, object));
        return new Baseline(tips, state);
    }

    /** New versions are no difference. A version, a file or a checksum that was there and is not any more is one. */
    private boolean everythingIsThere(long projectId, Baseline baseline) {
        try {
            if (!baseline.objects().keySet().containsAll(repos.objectPointersFrom(projectId, baseline.tips()))) return false;
        } catch (IOException | RuntimeException e) {
            log.warn("A version could not be read again: project={}", projectId, e);
            return false;
        }
        for (var object : baseline.objects().entrySet()) {
            if (object.getValue() && !intact(projectId, object.getKey())) {
                log.warn("A version object is not as before: project={}, object={}", projectId, object.getKey().sha256());
                return false;
            }
        }
        return true;
    }

    private boolean intact(long projectId, ObjectRef object) {
        try { repos.objects().verify(projectId, object); return true; } catch (IOException e) { return false; }
    }

    /** Brings an interrupted run to an end. Leaves everything where it is when that is not possible now. */
    void recover(long projectId) {
        if (!sharing.pending(projectId)) return;
        try {
            Baseline baseline = null;
            if (!sharing.restoring(projectId)) {
                try { baseline = sharing.baseline(projectId); }
                catch (IOException | RuntimeException e) { log.warn("Baseline is unreadable: project={}", projectId, e); }
            }
            if (sharing.kept(projectId).isEmpty()) {
                sharing.finish(projectId);
            } else if (baseline != null && everythingIsThere(projectId, baseline)) {
                sharing.deleteKept(projectId, Map.of());
            } else {
                recovered.put(projectId, sharing.putBack(projectId) ? ProblemKind.RESTORED : ProblemKind.UNFINISHED);
            }
            log.info("Interrupted space sharing was brought to an end: project={}", projectId);
        } catch (IOException | RuntimeException e) {
            recovered.put(projectId, ProblemKind.UNFINISHED);
            log.warn("Interrupted space sharing could not be brought to an end: project={}", projectId, e);
        }
    }
}
