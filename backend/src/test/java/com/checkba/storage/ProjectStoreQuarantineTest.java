// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.storage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** dev-board#2207: a new project never adopts the id-keyed folder or memory repo of an earlier database's project. */
class ProjectStoreQuarantineTest {
    @TempDir Path root;

    private ProjectStoreQuarantine quarantine() {
        ProjectStorageResolver storage = mock(ProjectStorageResolver.class);
        when(storage.globalRoot()).thenReturn(root);
        return new ProjectStoreQuarantine(storage);
    }

    private Path write(String rel, String text) throws Exception {
        Path p = root.resolve(rel);
        Files.createDirectories(p.getParent());
        Files.writeString(p, text);
        return p;
    }

    private List<Path> orphans() throws Exception {
        if (!Files.isDirectory(root.resolve("orphaned"))) return List.of();
        try (var s = Files.list(root.resolve("orphaned"))) {
            return s.filter(Files::isDirectory).sorted().toList();
        }
    }

    @Test
    void anOldProjectsFolderAndMemoryAreMovedAsideNotDeleted() throws Exception {
        write("projects/1/contract.docx", "old contract");
        write("repos/project-1-memory.git/objects/aa/bb", "old memory object");
        write("repos/memory-worktrees/project-1-memory/notes.md", "old memory note");
        write("projects/2/other.docx", "another project");

        quarantine().quarantineLeftovers(1, true);

        assertFalse(Files.exists(root.resolve("projects/1")), "the new project 1 starts with an empty folder");
        assertFalse(Files.exists(root.resolve("repos/project-1-memory.git")), "and without the old memory");
        assertFalse(Files.exists(root.resolve("repos/memory-worktrees/project-1-memory")));
        assertEquals("another project", Files.readString(root.resolve("projects/2/other.docx")), "other ids untouched");
        var moved = orphans();
        assertEquals(3, moved.size(), moved.toString());
        assertEquals("old contract", Files.readString(moved.stream().filter(p -> p.getFileName().toString().endsWith("projects-1")).findFirst().orElseThrow().resolve("contract.docx")));
        assertTrue(moved.stream().anyMatch(p -> p.getFileName().toString().endsWith("repos-project-1-memory.git")
                && Files.exists(p.resolve("objects/aa/bb"))), "memory history kept");
        assertTrue(Files.readString(root.resolve("orphaned/README.txt")).contains("Nothing was deleted"));
    }

    @Test
    void aLocalFolderProjectKeepsTheManagedPathButStillGetsAFreshMemory() throws Exception {
        write("projects/3/contract.docx", "belongs to an old managed project 3");
        write("repos/project-3-memory.git/HEAD", "ref: refs/heads/master");

        quarantine().quarantineLeftovers(3, false);

        assertTrue(Files.exists(root.resolve("projects/3/contract.docx")), "a local-folder project never uses projects/{id}");
        assertFalse(Files.exists(root.resolve("repos/project-3-memory.git")));
        assertEquals(1, orphans().size());
    }

    @Test
    void nothingThereOrAnEmptyFolderMovesNothing() throws Exception {
        Files.createDirectories(root.resolve("projects/4"));
        quarantine().quarantineLeftovers(4, true);
        quarantine().quarantineLeftovers(5, true);
        assertTrue(Files.isDirectory(root.resolve("projects/4")), "an empty folder is simply reused");
        assertFalse(Files.exists(root.resolve("orphaned")));
    }

    @Test
    void twoResetsOnTheSameSecondDoNotOverwriteEachOther() throws Exception {
        write("projects/6/a.txt", "first");
        var q = quarantine();
        q.quarantineLeftovers(6, true);
        write("projects/6/a.txt", "second");
        q.quarantineLeftovers(6, true);
        var texts = orphans().stream().map(p -> {
            try { return Files.readString(p.resolve("a.txt")); } catch (Exception e) { return "?"; }
        }).sorted().toList();
        assertEquals(List.of("first", "second"), texts);
    }
}
