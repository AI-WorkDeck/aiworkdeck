// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.version;

import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.service.ProjectFileAccessService;
import com.checkba.service.ProjectFileService;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * 版本操作带进文件夹的「不给 AI 看」的文件（dev-board#3044）。合并、切稿、退回都是先写盘、后登记，冲突时还要等律师裁决，
 * 可能隔几天；这段时间文件夹对账会把它们登记成没有标记的行。所以写盘之前先把路径记下来，记着的路径 AI 一律读不到，
 * 等每条路径的行都有了自己的标记（或文件已不在）才划掉。对方的清单读不出来时，把它要写的路径全部记下。
 *
 * <p>清单存在仓库目录里（{@value #FILE}），软件中途重启后照样有效。没有清单、仓库却停在合并中（升级前留下的），按对方那一版现算。
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class IncomingFiles implements ProjectFileAccessService.IncomingPlaces {
    private static final String FILE = "awd-incoming";
    private static final ObjectMapper JSON = new ObjectMapper();

    private final ProjectRepoService repoService;
    private final ProjectTreeManifestService manifestService;
    private final ProjectFileRepository files;
    private final ObjectProvider<ProjectFileService> fileService;

    /** head = 开始写盘前工作区所在的那一版；回到它说明没有带进来。null = 说不准。paths：比较用的写法 → 原写法。 */
    private record State(String head, Map<String, String> paths) {
        static final State NONE = new State(null, Map.of());
    }
    private record Stored(String head, List<String> paths) {}

    private final Map<Long, State> known = new ConcurrentHashMap<>();
    private final Set<Long> receiving = ConcurrentHashMap.newKeySet();

    @PostConstruct void register() { ProjectFileAccessService.setIncomingPlaces(this); }
    @PreDestroy void unregister() { ProjectFileAccessService.clearIncomingPlaces(this); }

    /** 本机自己的历史：切稿、退回、结束工作。那一版没有清单是正常的（开启版本记录之前的历史），只有读坏了才全部挡住。 */
    public <T> T receiveOwn(long projectId, Collection<String> refs, Collection<String> alsoKept, Supplier<T> body) {
        return receive(projectId, "HEAD", true, refs, alsoKept, body);
    }

    /**
     * 别人的版本。body 要把 refs 里的内容写进工作区并登记好；调用方已持版本锁。from = 工作区写盘前的那一版，null = 空文件夹。
     * body 期间对账让开整个项目。
     */
    public <T> T receive(long projectId, String from, Collection<String> refs, Supplier<T> body) {
        return receive(projectId, from, false, refs, List.of(), body);
    }

    private <T> T receive(long projectId, String from, boolean own, Collection<String> refs, Collection<String> alsoKept, Supplier<T> body) {
        Supplier<T> kept = () -> {
            boolean outer = receiving.add(projectId);
            try {
                note(projectId, from, own, refs, alsoKept);
                return body.get();
            } finally {
                if (outer) {
                    try {
                        settle(projectId);
                    } catch (RuntimeException e) {
                        log.warn("来件还没落定，先继续不给 AI 看: project={}", projectId, e);
                    } finally {
                        receiving.remove(projectId);
                    }
                }
            }
        };
        ProjectFileService service = fileService.getIfAvailable();
        return service == null ? kept.get() : service.holdProject(projectId, kept);
    }

    /** 「两份都留」另存的那一份：原文件不给看，它也不给看。写盘之前调用。 */
    public void also(long projectId, String rel, String copyRel) {
        String path = "projects/" + projectId + "/" + rel;
        boolean kept = state(projectId).paths().containsKey(key(rel))
                || files.findByProjectIdAndFilePathAndIsDeletedFalse(projectId, path).stream().anyMatch(f -> !ProjectFileAccessService.canAiRead(f));
        if (kept) add(projectId, null, List.of(copyRel));
    }

    /** 对账收尾时调用：上一次没走完（中途退出）留下的，行已经登记好了就落定。 */
    public void settleIfIdle(long projectId) {
        try {
            if (!state(projectId).paths().isEmpty() && !receiving.contains(projectId)) settle(projectId);
        } catch (RuntimeException e) {
            log.warn("来件还没落定，先继续不给 AI 看: project={}", projectId, e); // 对账已经做完，不能因此算失败
        }
    }

    @Override public boolean covers(ProjectFile file) {
        if (file == null || file.getProjectId() == null || file.getFilePath() == null || Boolean.FALSE.equals(file.getAiBlocked())) return false;
        Map<String, String> paths = state(file.getProjectId()).paths();
        return !paths.isEmpty() && paths.containsKey(key(relative(file)));
    }

    @Override public boolean concerns(Long projectId) {
        return projectId != null && !state(projectId).paths().isEmpty();
    }

    @Override public Set<String> paths(Long projectId) {
        if (!concerns(projectId)) return Set.of();
        Map<String, String> paths = new HashMap<>(state(projectId).paths());
        for (ProjectFile f : files.findByProjectId(projectId)) {
            // 律师已经改成可以给 AI 看
            if (Boolean.FALSE.equals(f.getAiBlocked()) && live(f)) paths.remove(key(relative(f)));
        }
        Set<String> out = new HashSet<>();
        paths.values().forEach(rel -> out.add("projects/" + projectId + "/" + rel));
        return out;
    }

    @Override public Set<Long> projects() {
        Set<Long> out = new HashSet<>();
        Path repos = repoService.gitDir(0).getParent();
        if (repos != null && Files.isDirectory(repos)) {
            try (Stream<Path> all = Files.list(repos)) {
                all.map(p -> p.getFileName().toString()).filter(n -> n.matches("project-\\d{1,18}\\.git"))
                        .map(n -> Long.parseLong(n.substring("project-".length(), n.length() - ".git".length())))
                        .filter(this::concerns).forEach(out::add);
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        }
        return out;
    }

    /** 写盘之前记下。 */
    private void note(long projectId, String from, boolean own, Collection<String> refs, Collection<String> alsoKept) {
        String fromSha = from == null ? null : repoService.resolveRef(projectId, from);
        Set<String> paths = new HashSet<>(alsoKept);
        for (String ref : refs) paths.addAll(kept(projectId, fromSha, own, ref));
        String head = repoService.resolveRef(projectId, "HEAD");
        // HEAD 已经先走到新版（推送、克隆）时，「HEAD 没动」说明不了文件没动
        add(projectId, Objects.equals(fromSha, head) ? head : null, paths);
    }

    private Set<String> kept(long projectId, String from, boolean own, String ref) {
        try {
            Set<String> listed = manifestService.keptFromAiAt(projectId, ref);
            if (listed != null) return listed;
            if (own) return Set.of();
        } catch (VersionException unreadable) {
            log.warn("那一版的文件清单读不出来，它带来的文件都先不给 AI 看: project={}", projectId);
        }
        Stream<String> written = from == null ? repoService.listPaths(projectId, ref).stream()
                : repoService.diffNameStatus(projectId, from, ref).stream()
                        .filter(c -> c.type() != FileChange.Type.DELETE).map(FileChange::path);
        return new HashSet<>(written.filter(p -> !p.startsWith(".awd/")).toList());
    }

    private synchronized void add(long projectId, String head, Collection<String> rels) {
        State before = state(projectId);
        Map<String, String> paths = new LinkedHashMap<>(before.paths());
        rels.forEach(rel -> paths.putIfAbsent(key(rel), rel));
        if (!paths.equals(before.paths())) store(projectId, new State(before.paths().isEmpty() ? head : before.head(), Map.copyOf(paths)));
    }

    /**
     * 逐条划掉：文件没动过、已经不在、或行自己有了标记（含律师改回）。行还没人决定过的，记成推测的「不给 AI 看」，律师可以改回。
     * 盘上有而没有行的继续记着，等对账登记。合并还没完成时一条都不动。
     */
    private void settle(long projectId) {
        State state = state(projectId);
        if (state.paths().isEmpty() || repoService.repositoryMerging(projectId)) return;
        boolean back = state.head() != null && state.head().equals(repoService.resolveRef(projectId, "HEAD"));
        Path work = repoService.workTree(projectId);
        Map<String, List<ProjectFile>> rows = new HashMap<>();
        for (ProjectFile f : files.findByProjectId(projectId)) {
            if (live(f) && f.getFilePath() != null) rows.computeIfAbsent(key(relative(f)), k -> new java.util.ArrayList<>()).add(f);
        }
        Map<String, String> left = new LinkedHashMap<>();
        state.paths().forEach((key, rel) -> {
            if (!Files.exists(work.resolve(rel)) || back && !repoService.isPathDirty(projectId, rel)) return;
            List<ProjectFile> here = rows.getOrDefault(key, List.of());
            if (here.isEmpty()) left.put(key, rel);
            for (ProjectFile f : here) {
                if (f.getAiBlocked() == null) files.updateAiBlock(f.getId(), true, LocalDateTime.now(), f.getAiRedactedFileId(), true, true);
            }
        });
        synchronized (this) {
            if (known.get(projectId) == state) store(projectId, left.isEmpty() ? State.NONE : new State(state.head(), Map.copyOf(left)));
        }
    }

    private State state(long projectId) {
        State state = known.get(projectId);
        if (state != null) return state;
        State loaded = load(projectId);
        State raced = known.putIfAbsent(projectId, loaded);
        return raced == null ? loaded : raced;
    }

    private State load(long projectId) {
        if (!repoService.repositoryExists(projectId)) return State.NONE;
        Path file = file(projectId);
        // 这里每次判断 AI 能不能读都会经过：平时只看这两个文件在不在，不打开仓库
        boolean stored = Files.exists(file), merging = Files.exists(repoService.gitDir(projectId).resolve("MERGE_HEAD"));
        if (!stored && !merging) return State.NONE;
        // 目录属于另一个项目时版本记录是暂停的，里面的清单与这个文件夹无关，文件照常可用（dev-board#2204）
        if (!repoService.ownsRepository(projectId)) return State.NONE;
        if (stored) {
            try {
                Stored list = JSON.readValue(Files.readAllBytes(file), Stored.class);
                return of(list.head(), list.paths());
            } catch (IOException | RuntimeException e) {
                log.warn("来件清单读不出来，按仓库现状重算: project={}", projectId, e);
            }
        }
        if (!merging) return State.NONE;
        String head = repoService.resolveRef(projectId, "HEAD"), theirs = repoService.mergeHeadRef(projectId);
        Set<String> paths = new HashSet<>(kept(projectId, theirs, false, head));
        if (theirs != null) paths.addAll(kept(projectId, head, false, theirs));
        return of(head, paths);
    }

    private static State of(String head, Collection<String> rels) {
        Map<String, String> paths = new HashMap<>();
        rels.forEach(rel -> paths.putIfAbsent(key(rel), rel));
        return paths.isEmpty() ? State.NONE : new State(head, Map.copyOf(paths));
    }

    private void store(long projectId, State state) {
        Path file = file(projectId);
        try {
            if (state.paths().isEmpty()) {
                Files.deleteIfExists(file);
            } else {
                Path temp = file.resolveSibling(FILE + ".tmp");
                Files.write(temp, JSON.writeValueAsBytes(new Stored(state.head(), state.paths().values().stream().sorted().toList())));
                try {
                    Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        } catch (IOException e) {
            // 记不下来就不许写盘：否则重启之后没有人知道它们不给 AI 看
            throw new VersionException("记录来件失败: project=" + projectId, e);
        }
        known.put(projectId, state);
    }

    private Path file(long projectId) { return repoService.gitDir(projectId).resolve(FILE); }

    private static boolean live(ProjectFile f) { return !Boolean.TRUE.equals(f.getIsDeleted()) && !Boolean.TRUE.equals(f.getIsFolder()); }

    private static String relative(ProjectFile f) {
        String path = ProjectFileAccessService.pathKey(f.getFilePath()), prefix = "projects/" + f.getProjectId() + "/";
        return path != null && path.startsWith(prefix) ? path.substring(prefix.length()) : path;
    }

    private static String key(String rel) {
        return rel == null ? "" : ProjectFileAccessService.pathKey(rel).toLowerCase(Locale.ROOT);
    }
}
