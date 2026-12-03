// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.vault;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class VaultPathsTest {

    @TempDir
    Path tmp;
    Path root;

    @BeforeEach
    void setUp() throws Exception {
        root = Files.createDirectories(tmp.resolve("vault")).toRealPath();
        Files.createDirectories(root.resolve("notes"));
        Files.writeString(root.resolve("notes/a.md"), "a");
    }

    @Test
    void acceptsNormalRelativePaths() {
        assertEquals(root.resolve("notes/a.md"), VaultPaths.resolve(root, "notes/a.md", false));
        assertEquals(root.resolve("new/deeper/b.md"), VaultPaths.resolve(root, "new/deeper/b.md", false));
        assertEquals(root.resolve("中文 笔记.md"), VaultPaths.resolve(root, "中文 笔记.md", false));
        assertEquals(root, VaultPaths.resolve(root, "", true));
    }

    @Test
    void rejectsTraversalAbsoluteAndOddInput() {
        for (String bad : new String[]{"../x.md", "notes/../../x.md", "/etc/passwd", "notes//a.md", "./a.md",
                "notes\\..\\x", "C:/x.md", "a\0.md", ""}) {
            assertThrows(VaultPaths.InvalidPathException.class, () -> VaultPaths.resolve(root, bad, false), bad);
        }
    }

    @Test
    void rejectsHiddenSegmentsSoObsidianConfigIsNeverTouched() {
        for (String bad : new String[]{".obsidian/app.json", ".trash/a.md", "notes/.git/config", ".hidden.md"}) {
            assertThrows(VaultPaths.InvalidPathException.class, () -> VaultPaths.resolve(root, bad, false), bad);
        }
    }

    @Test
    void rejectsSymlinkedFolderEscapingTheVault() throws Exception {
        Path outside = Files.createDirectories(tmp.resolve("outside"));
        Files.writeString(outside.resolve("secret.md"), "s");
        Files.createSymbolicLink(root.resolve("link"), outside);
        assertThrows(VaultPaths.InvalidPathException.class, () -> VaultPaths.resolve(root, "link/secret.md", false));
        assertThrows(VaultPaths.InvalidPathException.class, () -> VaultPaths.resolve(root, "link/new.md", false));
    }

    @Test
    void rejectsSymlinkedFileEvenInsideTheVault() throws Exception {
        Path outside = Files.writeString(tmp.resolve("outside.md"), "o");
        Files.createSymbolicLink(root.resolve("notes/alias.md"), outside);
        assertThrows(VaultPaths.InvalidPathException.class, () -> VaultPaths.resolve(root, "notes/alias.md", false));
    }

    @Test
    void rootItselfMayBeASymlink() throws Exception {
        Path link = Files.createSymbolicLink(tmp.resolve("rootlink"), root);
        Path real = link.toRealPath();
        assertEquals(real.resolve("notes/a.md"), VaultPaths.resolve(real, "notes/a.md", false));
    }

    @Test
    void relativizeSkipsHiddenAndOutside() {
        assertEquals("notes/a.md", VaultPaths.relativize(root, root.resolve("notes/a.md")));
        assertNull(VaultPaths.relativize(root, root.resolve(".obsidian/workspace.json")));
        assertNull(VaultPaths.relativize(root, root.resolve("notes/.a.md.awd-x.tmp")));
        assertNull(VaultPaths.relativize(root, tmp.resolve("elsewhere.md")));
        assertNull(VaultPaths.relativize(root, root));
    }

    @Test
    void namesThatWouldBreakObsidianLinksAreRejected() {
        assertTrue(VaultPaths.isValidName("Lease memo (v2).md"));
        for (String bad : new String[]{"a#b.md", "a^b.md", "a[b].md", "a|b.md", "a/b.md", ".hidden.md", " "}) {
            assertFalse(VaultPaths.isValidName(bad), bad);
        }
    }

    @Test
    void folderNameIsSafe() {
        assertEquals("Acme Legal", VaultPaths.folderName("Acme/ Legal", "Team"));
        assertEquals("AI answer lease risks", VaultPaths.folderName("## AI answer: lease [[risks]]", "Team"));
        assertEquals("Team", VaultPaths.folderName(" .. ", "Team"));
        assertEquals("北京团队", VaultPaths.folderName("北京团队", "Team"));
    }
}
