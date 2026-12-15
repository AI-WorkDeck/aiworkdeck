// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.storage;

import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;

/**
 * dev-board#2207: per-project stores keyed only by the local database id.
 *
 * <p>The managed folder {@code {globalRoot}/projects/{id}} and the project memory repository
 * {@code {globalRoot}/repos/project-{id}-memory.git} (+ its work tree) are named after the H2 auto-increment id. When two
 * databases share one storage root (database reset with {@code data/} kept, an older {@code local.mv.db} restored,
 * {@code AWD_HOME}-isolated dev runs), a NEW project N would adopt the old project N's files and memory, and
 * deleting it would delete them.
 *
 * <p>A project that has just been created cannot own anything yet, so whatever already sits at those paths belongs to
 * a project from another database. It is moved aside to {@code {globalRoot}/orphaned/<time>-…} with a README, never
 * deleted, and logged. The version repository keeps its own guard ({@code RepoIdentityGuard}, dev-board#2204).
 */
@Component
public class ProjectStoreQuarantine {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(ProjectStoreQuarantine.class);
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC);

    private final ProjectStorageResolver storage;

    public ProjectStoreQuarantine(ProjectStorageResolver storage) {
        this.storage = storage;
    }

    /**
     * Move leftovers of an earlier database's project {@code id} out of the way of the project just created.
     *
     * @param managed the project has no local folder of its own, so {@code projects/{id}} would be its folder
     */
    public void quarantineLeftovers(long id, boolean managed) {
        Path root = storage.globalRoot();
        String when = STAMP.format(Instant.now());
        if (managed) moveAsideIfNotEmpty(root.resolve("projects").resolve(Long.toString(id)), root, when, "projects-" + id);
        String repoKey = "project-" + id + "-memory";
        moveAsideIfNotEmpty(root.resolve("repos").resolve(repoKey + ".git"), root, when, "repos-" + repoKey + ".git");
        moveAsideIfNotEmpty(root.resolve("repos").resolve("memory-worktrees").resolve(repoKey), root, when,
                "repos-memory-worktrees-" + repoKey);
    }

    private static void moveAsideIfNotEmpty(Path dir, Path root, String when, String name) {
        try {
            if (!Files.isDirectory(dir) || isEmpty(dir)) return;
            Path parking = root.resolve("orphaned");
            Files.createDirectories(parking);
            Path target = parking.resolve(when + "-" + name);
            for (int i = 2; Files.exists(target); i++) target = parking.resolve(when + "-" + name + "-" + i);
            Files.move(dir, target);
            writeReadme(parking);
            log.warn("dev-board#2207: {} belonged to a project from another database; moved to {} (nothing deleted)", dir, target);
        } catch (IOException | RuntimeException e) {
            // Never block creating a project over this; the old content stays where it was.
            log.error("dev-board#2207: could not move leftover {} aside: {}", dir, e.toString());
        }
    }

    private static boolean isEmpty(Path dir) throws IOException {
        try (var entries = Files.list(dir)) {
            return entries.findAny().isEmpty();
        }
    }

    private static void writeReadme(Path parking) throws IOException {
        Path readme = parking.resolve("README.txt");
        if (Files.exists(readme)) return;
        Files.writeString(readme, """
                These folders belonged to projects created under an earlier local database (for example after the
                database was reset or restored). A new project received the same internal number, so the old files
                and AI memory were moved here instead of being mixed into the new project. Nothing was deleted.

                这些文件夹属于之前那个本机数据库里的项目（例如数据库被重置或从备份恢复之后）。新建的项目恰好分到了
                同一个内部编号，为了不把旧文件和 AI 记忆混进新项目，已原样移到这里，没有删除任何内容。
                """, StandardCharsets.UTF_8);
    }
}
