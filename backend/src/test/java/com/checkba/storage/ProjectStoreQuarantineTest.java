// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.storage;

import com.checkba.model.entity.Project;
import com.checkba.repository.ProjectRepository;
import org.eclipse.jgit.storage.file.FileBasedConfig;
import org.eclipse.jgit.util.FS;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** dev-board#2207: a new project never adopts the id-keyed folder or memory of an earlier database's project. */
class ProjectStoreQuarantineTest {
    @TempDir Path root;
    @TempDir Path caseFolder;
    final ProjectRepository projects = mock(ProjectRepository.class);

    @SuppressWarnings("unchecked")
    private ProjectStoreQuarantine quarantine(boolean enabled) {
        ProjectStorageResolver storage = mock(ProjectStorageResolver.class);
        when(storage.globalRoot()).thenReturn(root);
        ObjectProvider<ProjectRepository> pp = mock(ObjectProvider.class);
        when(pp.getIfAvailable()).thenReturn(projects);
        return new ProjectStoreQuarantine(storage, pp, enabled);
    }

    private ProjectStoreQuarantine quarantine() { return quarantine(true); }

    private static Project project(long id, String localRoot) {
        Project p = new Project();
        p.setId(id);
        p.setUid("uid-" + id + "-" + System.nanoTime());
        p.setUserId(7L);
        p.setLocalRoot(localRoot);
        return p;
    }

    private Path write(String rel, String text) throws Exception {
        Path p = root.resolve(rel);
        Files.createDirectories(p.getParent());
        Files.writeString(p, text);
        return p;
    }

    private void memoryRepo(long id, String stampedLocalRoot) throws Exception {
        write("repos/project-" + id + "-memory.git/config", "[core]\n\tbare = false\n");
        write("repos/project-" + id + "-memory.git/objects/aa/bb", "memory object");
        write("repos/memory-worktrees/project-" + id + "-memory/notes.md", "memory note");
        if (stampedLocalRoot != null) {
            FileBasedConfig c = new FileBasedConfig(root.resolve("repos/project-" + id + "-memory.git/config").toFile(), FS.DETECTED);
            c.load();
            c.setString("awd", null, "localRoot", stampedLocalRoot);
            c.save();
        }
    }

    private List<Path> orphanDirs() throws Exception {
        if (!Files.isDirectory(root.resolve("orphaned"))) return List.of();
        try (var s = Files.list(root.resolve("orphaned"))) {
            return s.filter(Files::isDirectory).sorted().toList();
        }
    }

    private String config(long id, String key) throws Exception {
        FileBasedConfig c = new FileBasedConfig(root.resolve("repos/project-" + id + "-memory.git/config").toFile(), FS.DETECTED);
        c.load();
        return c.getString("awd", null, key);
    }

    @Test
    void anOldManagedProjectsFolderAndMemoryAreMovedAsideRecordedAndAnnounced() throws Exception {
        write("projects/1/contract.docx", "old contract");
        memoryRepo(1, null);
        write("projects/2/other.docx", "another project");

        var outcome = quarantine().quarantineLeftovers(project(1, null));

        assertFalse(Files.exists(root.resolve("projects/1")), "the new project 1 starts with an empty folder");
        assertFalse(Files.exists(root.resolve("repos/project-1-memory.git")), "and without the old memory");
        assertFalse(Files.exists(root.resolve("repos/memory-worktrees/project-1-memory")));
        assertEquals("another project", Files.readString(root.resolve("projects/2/other.docx")), "other ids untouched");
        assertEquals(3, orphanDirs().size(), orphanDirs().toString());
        assertTrue(orphanDirs().stream().anyMatch(p -> p.getFileName().toString().endsWith("projects-1") && Files.exists(p.resolve("contract.docx"))));
        assertEquals(3, outcome.moved().size());
        String record = Files.readString(outcome.recordFile());
        assertTrue(record.contains("\"projectId\" : 1") && record.contains("contract") == false && record.contains("projects/1"), record);
        assertTrue(Files.readString(root.resolve("orphaned/README.txt")).contains("Nothing was deleted"));
        // the record is the notice: the local message-centre source lists it, unread, until it is opened
        ProjectStorageResolver storage = mock(ProjectStorageResolver.class);
        when(storage.globalRoot()).thenReturn(root);
        var source = new LocalStorageMessageCenterSource(storage);
        var snapshot = source.list(7L, 20);
        assertEquals(1, snapshot.items().size());
        assertEquals(1, snapshot.unread());
        assertTrue(snapshot.items().get(0).body().contains(root.resolve("orphaned").toString()), snapshot.items().get(0).body());
        assertEquals(1L, snapshot.items().get(0).projectId());
        source.markRead(7L, snapshot.items().get(0).id());
        assertEquals(0, source.list(7L, 20).unread());
        assertNull(source.target(7L, "../../etc/passwd").get("x"));
    }

    /** Review M1: KW "database recovery" re-opens the same case folder on a fresh database; its memory is its own. */
    @Test
    void theSameCaseFolderReopenedOnAFreshDatabaseKeepsItsMemory() throws Exception {
        String folder = caseFolder.toAbsolutePath().normalize().toString();
        memoryRepo(3, folder);
        write("projects/3/contract.docx", "belongs to an old managed project 3");

        var p = project(3, folder);
        var outcome = quarantine().quarantineLeftovers(p);

        assertTrue(Files.exists(root.resolve("repos/project-3-memory.git/objects/aa/bb")), "memory adopted, not moved");
        assertTrue(Files.exists(root.resolve("repos/memory-worktrees/project-3-memory/notes.md")));
        assertEquals(p.getUid(), config(3, "projectUid"), "re-stamped with the new uid");
        assertTrue(Files.exists(root.resolve("projects/3/contract.docx")), "a local-folder project never uses projects/{id}");
        assertTrue(outcome.moved().isEmpty());
    }

    /** Writes the version repository's [awd] stamp (RepoIdentityGuard, dev-board#2204). */
    private void versionRepo(long id, String uid, String stampedLocalRoot) throws Exception {
        write("repos/project-" + id + ".git/config", "[core]\n\tbare = false\n");
        write("repos/project-" + id + ".git/objects/cc/dd", "version object");
        FileBasedConfig c = new FileBasedConfig(root.resolve("repos/project-" + id + ".git/config").toFile(), FS.DETECTED);
        c.load();
        if (uid != null) c.setString("awd", null, "projectUid", uid);
        if (stampedLocalRoot != null) c.setString("awd", null, "localRoot", stampedLocalRoot);
        c.save();
    }

    /** Unstamped memory from before this change: the version repository's folder stamp says whose it is. */
    @Test
    void memoryFromBeforeThisChangeIsKeptForALocalFolderProjectAndStamped() throws Exception {
        String folder = caseFolder.toAbsolutePath().normalize().toString();
        memoryRepo(4, null);
        versionRepo(4, "uid-old-4", folder);
        var outcome = quarantine().quarantineLeftovers(project(4, folder));
        assertTrue(Files.exists(root.resolve("repos/project-4-memory.git/objects/aa/bb")));
        assertEquals(folder, config(4, "localRoot"));
        assertTrue(outcome.moved().isEmpty());
    }

    /** Release review M: after a database recovery, case B must not adopt case A's unstamped memory. */
    @Test
    void unstampedMemoryOfAnotherCaseFolderIsMovedAwayFromALocalFolderProject() throws Exception {
        String folder = caseFolder.toAbsolutePath().normalize().toString();
        memoryRepo(11, null);
        versionRepo(11, "uid-old-11", "/somewhere/else/case-a");
        var outcome = quarantine().quarantineLeftovers(project(11, folder));
        assertFalse(Files.exists(root.resolve("repos/project-11-memory.git")), "case A's memory is not adopted");
        assertFalse(Files.exists(root.resolve("repos/memory-worktrees/project-11-memory")));
        assertEquals(2, outcome.moved().size());
        assertTrue(Files.exists(root.resolve("repos/project-11.git/objects/cc/dd")), "the version repository keeps its own guard");
    }

    /** A version repository stamped for a managed project (no folder) means the memory was a managed project's. */
    @Test
    void unstampedMemoryOfAManagedProjectIsMovedAwayFromALocalFolderProject() throws Exception {
        memoryRepo(12, null);
        versionRepo(12, "uid-old-12", null);
        var outcome = quarantine().quarantineLeftovers(project(12, caseFolder.toString()));
        assertFalse(Files.exists(root.resolve("repos/project-12-memory.git")));
        assertEquals(2, outcome.moved().size());
    }

    /** Neither repository carries a stamp (both from before #2204/#2207): nothing to tell them apart, keep it. */
    @Test
    void unstampedMemoryWithNoStampedVersionRepositoryIsKept() throws Exception {
        String folder = caseFolder.toAbsolutePath().normalize().toString();
        memoryRepo(13, null);
        var outcome = quarantine().quarantineLeftovers(project(13, folder));
        assertTrue(Files.exists(root.resolve("repos/project-13-memory.git/objects/aa/bb")));
        assertEquals(folder, config(13, "localRoot"));
        assertTrue(outcome.moved().isEmpty());
    }

    @Test
    void anotherFoldersMemoryIsMovedAwayFromALocalFolderProject() throws Exception {
        memoryRepo(5, "/somewhere/else/case");
        var outcome = quarantine().quarantineLeftovers(project(5, caseFolder.toString()));
        assertFalse(Files.exists(root.resolve("repos/project-5-memory.git")));
        assertFalse(Files.exists(root.resolve("repos/memory-worktrees/project-5-memory")));
        assertEquals(2, outcome.moved().size());
    }

    @Test
    void nothingThereOrAnEmptyFolderMovesNothingAndSaysNothing() throws Exception {
        Files.createDirectories(root.resolve("projects/6"));
        quarantine().quarantineLeftovers(project(6, null));
        quarantine().quarantineLeftovers(project(7, null));
        assertTrue(Files.isDirectory(root.resolve("projects/6")), "an empty folder is simply reused");
        assertFalse(Files.exists(root.resolve("orphaned")));
    }

    @Test
    void switchedOffItDoesNothing() throws Exception {
        write("projects/8/a.txt", "x");
        assertNull(quarantine(false).quarantineLeftovers(project(8, null)));
        assertTrue(Files.exists(root.resolve("projects/8/a.txt")));
    }

    /** Review point 3: a repository that cannot move keeps its work tree with it, and the record says so. */
    @Test
    void aMemoryRepositoryThatCannotMoveKeepsItsWorkTreeAndIsRecorded() throws Exception {
        memoryRepo(9, null);
        write("projects/9/a.txt", "x");
        Files.createDirectories(root.resolve("orphaned"));
        var q = quarantine();
        // occupy the exact target names so the moves cannot happen on this platform: make the parking dir read-only
        assumeTrue(root.resolve("orphaned").toFile().setWritable(false), "platform cannot make the parking dir read-only");
        try {
            var outcome = q.quarantineLeftovers(project(9, null));
            assertTrue(Files.exists(root.resolve("repos/project-9-memory.git/objects/aa/bb")));
            assertTrue(Files.exists(root.resolve("repos/memory-worktrees/project-9-memory/notes.md")), "work tree stays with its repository");
            assertFalse(outcome.failed().isEmpty());
            assertTrue(outcome.failed().stream().anyMatch(f -> f.contains("kept with its repository")), outcome.failed().toString());
        } finally {
            assertTrue(root.resolve("orphaned").toFile().setWritable(true), "restore write access for @TempDir cleanup");
        }
    }

    /** A record where nothing moved and every move failed is announced too: the leftovers are still in place. */
    @Test
    void aRecordWhereEveryMoveFailedIsAnnouncedAsNotMoved() throws Exception {
        write("orphaned/20261217-090000-project-14.json",
                "{\"projectId\":14,\"projectName\":\"B\",\"at\":\"2026-12-17T09:00:00Z\",\"moved\":[],\"kept\":[],"
                        + "\"notMoved\":[\"/x/repos/project-14-memory.git (AccessDeniedException)\"]}");
        write("orphaned/20261217-090001-project-15.json",
                "{\"projectId\":15,\"at\":\"2026-12-17T09:00:01Z\",\"moved\":[],\"kept\":[\"/x\"],\"notMoved\":[]}");
        ProjectStorageResolver storage = mock(ProjectStorageResolver.class);
        when(storage.globalRoot()).thenReturn(root);
        var snapshot = new LocalStorageMessageCenterSource(storage).list(7L, 20);
        assertEquals(1, snapshot.items().size(), "only the failed record is announced");
        assertEquals(1, snapshot.unread());
        assertEquals(14L, snapshot.items().get(0).projectId());
        assertEquals(StorageText.get("notMovedTitle"), snapshot.items().get(0).title());
        assertTrue(snapshot.items().get(0).body().contains(root.resolve("orphaned").toString()));
    }

    @Test
    void stampingAMemoryRepositoryRecordsItsCaseFolder() throws Exception {
        String folder = caseFolder.toAbsolutePath().normalize().toString();
        memoryRepo(10, null);
        var p = project(10, folder);
        when(projects.findById(10L)).thenReturn(Optional.of(p));
        quarantine().stampMemoryOwner(10);
        assertEquals(folder, config(10, "localRoot"));
        assertEquals(p.getUid(), config(10, "projectUid"));
    }
}
