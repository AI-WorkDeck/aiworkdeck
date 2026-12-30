// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.storage;

import com.checkba.model.entity.Project;
import com.checkba.repository.ProjectRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.eclipse.jgit.storage.file.FileBasedConfig;
import org.eclipse.jgit.util.FS;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * dev-board#2207: per-project stores keyed only by the local database id.
 *
 * <p>The managed folder {@code {globalRoot}/projects/{id}} and the project memory repository
 * {@code {globalRoot}/repos/project-{id}-memory.git} (+ its work tree) are named after the H2 auto-increment id. When two
 * databases share one storage root (database reset with {@code data/} kept, an older {@code local.mv.db} restored,
 * {@code AWD_HOME}-isolated dev runs), a NEW project N would adopt the old project N's files and memory, and
 * deleting it would delete them.
 *
 * <p>Right after a project row is inserted it cannot own anything yet, so leftovers at those paths are moved to
 * {@code {globalRoot}/orphaned/<time>-…} (never deleted), with a README and a per-event record that the message centre
 * shows as a notice ({@link LocalStorageMessageCenterSource}). Two exceptions, matching {@code RepoIdentityGuard} (dev-board#2204):
 * <ul>
 *   <li>a local-folder project re-opened on a fresh database (KW "database recovery") keeps the memory repository
 *       that is stamped with the same folder; memory without a stamp yet (from before this change) is judged by the
 *       version repository's folder stamp, and kept only if that matches or neither repository is stamped;</li>
 *   <li>a local-folder project never uses {@code projects/{id}}, so that folder is left alone.</li>
 * </ul>
 * The version repository keeps its own guard ({@code RepoIdentityGuard}).
 */
@Component
public class ProjectStoreQuarantine {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(ProjectStoreQuarantine.class);
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC);
    static final String SECTION = "awd";
    static final String KEY_PROJECT_UID = "projectUid";
    static final String KEY_LOCAL_ROOT = "localRoot";

    /** What happened for one new project; written as the event record and used for the notice. */
    public record Outcome(long projectId, Path recordFile, List<String> moved, List<String> kept, List<String> failed) {
        public boolean anyMoved() { return !moved.isEmpty(); }
    }

    private final ProjectStorageResolver storage;
    private final ObjectProvider<ProjectRepository> projects;
    private final boolean enabled;

    public ProjectStoreQuarantine(ProjectStorageResolver storage, ObjectProvider<ProjectRepository> projects,
                                  @Value("${awd.storage.quarantine.enabled:true}") boolean enabled) {
        this.storage = storage;
        this.projects = projects;
        this.enabled = enabled;
    }

    /** Called right after the project row is inserted (before anything writes to its stores). */
    public Outcome quarantineLeftovers(Project project) {
        if (!enabled || project == null || project.getId() == null) return null;
        long id = project.getId();
        Path root = storage.globalRoot();
        String when = STAMP.format(Instant.now());
        String localRoot = normalized(project.getLocalRoot());
        List<String> moved = new ArrayList<>(), kept = new ArrayList<>(), failed = new ArrayList<>();

        if (localRoot == null) {
            move(root.resolve("projects").resolve(Long.toString(id)), root, when, "projects-" + id, moved, failed);
        }
        String repoKey = "project-" + id + "-memory";
        Path memoryGit = root.resolve("repos").resolve(repoKey + ".git");
        Path memoryTree = root.resolve("repos").resolve("memory-worktrees").resolve(repoKey);
        if (notEmpty(memoryGit) || notEmpty(memoryTree)) {
            boolean sameFolder = localRoot != null && localRoot.equals(memoryOwnerFolder(root, id, memoryGit, localRoot));
            if (sameFolder) {
                // The same case folder re-opened on a fresh database: this memory is the case's own. Adopt it.
                stampMemory(memoryGit, project.getUid(), localRoot);
                kept.add(memoryGit.toString());
            } else {
                // Repository and work tree go together: the work tree is a materialisation of the repository.
                boolean ok = move(memoryGit, root, when, "repos-" + repoKey + ".git", moved, failed);
                if (ok) move(memoryTree, root, when, "repos-memory-worktrees-" + repoKey, moved, failed);
                else if (notEmpty(memoryTree)) failed.add(memoryTree + " (kept with its repository)");
            }
        }
        if (moved.isEmpty() && failed.isEmpty()) return new Outcome(id, null, moved, kept, failed);

        // The record is also the user's notice: LocalStorageMessageCenterSource lists it in the message centre.
        Path record = writeRecord(root, when, project, moved, kept, failed);
        return new Outcome(id, record, moved, kept, failed);
    }

    /**
     * Whether something an older project of this number left may still lie in this project's own folders: it could not be
     * moved aside, or there is no telling.
     */
    public boolean leftoversRemain(long projectId) {
        if (!enabled) return true;
        Path parking = storage.globalRoot().resolve("orphaned");
        if (!Files.exists(parking)) return false;
        var name = java.util.regex.Pattern.compile("\\d{8}-\\d{6}-project-" + projectId + "(-\\d+)?\\.json");
        try (var entries = Files.list(parking)) {
            for (Path record : entries.filter(p -> name.matcher(p.getFileName().toString()).matches()).toList()) {
                var notMoved = new com.fasterxml.jackson.databind.ObjectMapper().readTree(record.toFile()).path("notMoved");
                if (!notMoved.isArray() || !notMoved.isEmpty()) return true;
            }
            return false;
        } catch (IOException | RuntimeException e) {
            return true;
        }
    }

    /** Record which local-folder project a project memory repository belongs to (dev-board#2207). */
    public void stampMemoryOwner(long projectId) {
        if (!enabled) return;
        ProjectRepository repo = projects.getIfAvailable();
        Project project = repo == null ? null : repo.findById(projectId).orElse(null);
        if (project == null) return;
        Path gitDir = storage.globalRoot().resolve("repos").resolve("project-" + projectId + "-memory.git");
        if (!Files.isDirectory(gitDir)) return;
        String uid = project.getUid(), localRoot = normalized(project.getLocalRoot());
        if (Objects.equals(uid, readConfig(gitDir, KEY_PROJECT_UID)) && Objects.equals(localRoot, readConfig(gitDir, KEY_LOCAL_ROOT))) return;
        stampMemory(gitDir, uid, localRoot);
    }

    // ---------------------------------------------------------------------------------------------------------------

    private static String normalized(String localRoot) {
        if (localRoot == null || localRoot.isBlank()) return null;
        try {
            return Path.of(localRoot).toAbsolutePath().normalize().toString();
        } catch (RuntimeException e) {
            return localRoot.trim();
        }
    }

    /**
     * The case folder the memory repository belongs to: its own stamp; without one (memory from before this change),
     * the version repository's {@code [awd] localRoot} stamp ({@code repos/project-{id}.git}, dev-board#2204). A version
     * repository stamped for a managed project (uid, no folder) means the memory was not a local folder's. Only when
     * neither repository is stamped is there nothing to tell them apart, and the memory is taken as this folder's.
     */
    private static String memoryOwnerFolder(Path root, long id, Path memoryGit, String localRoot) {
        String stamped = readConfig(memoryGit, KEY_LOCAL_ROOT);
        if (stamped != null) return stamped;
        Path versionGit = root.resolve("repos").resolve("project-" + id + ".git");
        String versionRoot = readConfig(versionGit, KEY_LOCAL_ROOT);
        if (versionRoot != null && !versionRoot.isBlank()) return versionRoot;
        String versionUid = readConfig(versionGit, KEY_PROJECT_UID);
        if (versionUid != null && !versionUid.isBlank()) return null;
        return localRoot;
    }

    private static boolean notEmpty(Path dir) {
        if (!Files.isDirectory(dir)) return false;
        try (var entries = Files.list(dir)) {
            return entries.findAny().isPresent();
        } catch (IOException e) {
            return true; // cannot tell: treat as occupied
        }
    }

    private static boolean move(Path dir, Path root, String when, String name, List<String> moved, List<String> failed) {
        if (!notEmpty(dir)) return true;
        try {
            Path parking = root.resolve("orphaned");
            Files.createDirectories(parking);
            Path target = parking.resolve(when + "-" + name);
            for (int i = 2; Files.exists(target); i++) target = parking.resolve(when + "-" + name + "-" + i);
            Files.move(dir, target);
            writeReadme(parking);
            moved.add(dir + " -> " + target);
            log.warn("dev-board#2207: {} belonged to a project from another database; moved to {} (nothing deleted)", dir, target);
            return true;
        } catch (IOException | RuntimeException e) {
            // Never block creating a project over this; the old content stays where it was.
            failed.add(dir + " (" + e.getClass().getSimpleName() + ")");
            log.error("dev-board#2207: could not move leftover {} aside: {}", dir, e.toString());
            return false;
        }
    }

    private static String readConfig(Path gitDir, String key) {
        Path config = gitDir.resolve("config");
        if (!Files.isRegularFile(config)) return null;
        try {
            FileBasedConfig c = new FileBasedConfig(config.toFile(), FS.DETECTED);
            c.load();
            return c.getString(SECTION, null, key);
        } catch (Exception e) {
            return null;
        }
    }

    private static void stampMemory(Path gitDir, String uid, String localRoot) {
        Path config = gitDir.resolve("config");
        if (!Files.isRegularFile(config)) return;
        try {
            FileBasedConfig c = new FileBasedConfig(config.toFile(), FS.DETECTED);
            c.load();
            if (uid != null) c.setString(SECTION, null, KEY_PROJECT_UID, uid);
            if (localRoot != null) c.setString(SECTION, null, KEY_LOCAL_ROOT, localRoot);
            else c.unset(SECTION, null, KEY_LOCAL_ROOT);
            c.save();
        } catch (Exception e) {
            log.warn("dev-board#2207: could not stamp memory repository {}: {}", gitDir, e.toString());
        }
    }

    private static Path writeRecord(Path root, String when, Project project, List<String> moved, List<String> kept, List<String> failed) {
        long id = project.getId();
        try {
            Path parking = root.resolve("orphaned");
            Files.createDirectories(parking);
            Path record = parking.resolve(when + "-project-" + id + ".json");
            for (int i = 2; Files.exists(record); i++) record = parking.resolve(when + "-project-" + id + "-" + i + ".json");
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("projectId", id);
            body.put("projectName", project.getName());
            body.put("at", Instant.now().toString());
            body.put("moved", moved);
            body.put("kept", kept);
            body.put("notMoved", failed);
            Files.writeString(record, new ObjectMapper().writerWithDefaultPrettyPrinter().writeValueAsString(body), StandardCharsets.UTF_8);
            return record;
        } catch (IOException e) {
            log.warn("dev-board#2207: could not write the move record: {}", e.toString());
            return null;
        }
    }

    private static void writeReadme(Path parking) throws IOException {
        Path readme = parking.resolve("README.txt");
        if (Files.exists(readme)) return;
        Files.writeString(readme, """
                These folders belonged to projects created under an earlier local database (for example after the
                database was reset or restored). A new project received the same internal number, so the old files
                and AI memory were moved here instead of being mixed into the new project. Nothing was deleted.
                Each *.json file lists what one new project moved, kept or could not move.

                这些文件夹属于之前那个本机数据库里的项目（例如数据库被重置或从备份恢复之后）。新建的项目恰好分到了
                同一个内部编号，为了不把旧文件和 AI 记忆混进新项目，已原样移到这里，没有删除任何内容。
                每个 *.json 文件记录了一个新项目移走、保留或未能移走的内容。
                """, StandardCharsets.UTF_8);
    }
}
