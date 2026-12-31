// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.storage;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.DosFileAttributeView;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 只读的版本库对象在 Windows 上也要删得掉，外面的一样不碰（dev-board#3137）。Windows 发版机上也跑这个类。 */
class OwnedTreeTest {
    @TempDir Path temp;
    private Path repo, object, outside, neighbour;

    @BeforeEach void files() throws IOException {
        repo = Files.createDirectories(temp.resolve("project-1.git"));
        object = Files.writeString(Files.createDirectories(repo.resolve("objects/ab")).resolve("cd"), "object");
        Files.writeString(repo.resolve("HEAD"), "ref");
        outside = Files.writeString(Files.createDirectories(temp.resolve("outside")).resolve("keep.txt"), "keep");
        neighbour = Files.writeString(Files.createDirectories(temp.resolve("project-2.git/objects")).resolve("ef"), "object");
        for (Path file : new Path[]{object, outside, neighbour}) assertTrue(file.toFile().setReadOnly());
    }

    @Test @DisabledOnOs(OS.WINDOWS) void readOnlyFilesAndFoldersGoAndNothingElseIsTouched() throws IOException {
        // 里面的先删，所以只读的空目录就够了；有东西的只读目录 POSIX 自己就不让删里面的
        Path folder = Files.createDirectories(repo.resolve("objects/empty"));
        assertTrue(folder.toFile().setReadOnly());
        Files.createSymbolicLink(repo.resolve("link"), outside.getParent());
        try (WindowsLikeDisk disk = new WindowsLikeDisk()) {
            OwnedTree.delete(repo);
            assertEquals(Set.of(object, folder), disk.cleared, "只该去掉删不掉的那两个");
        }
        assertFalse(Files.exists(repo));
        untouched();
    }

    @Test @DisabledOnOs(OS.WINDOWS) void aFileInUseIsReportedAndTheRepositoryStaysRecognizable() throws IOException {
        try (WindowsLikeDisk disk = new WindowsLikeDisk()) {
            disk.inUse.add(object);
            assertThrows(IOException.class, () -> OwnedTree.delete(repo));
            assertTrue(Files.exists(object));
            assertFalse(object.toFile().canWrite(), "没删成，只读却被去掉了");
            assertTrue(Files.exists(repo.resolve("HEAD")), "没删完就先丢了归属");
            disk.inUse.clear();
            OwnedTree.delete(repo);
        }
        assertFalse(Files.exists(repo));
        untouched();
    }

    @Test @DisabledOnOs(OS.WINDOWS) void aLinkInPlaceOfTheFolderIsRemovedNotFollowed() throws IOException {
        Path link = Files.createSymbolicLink(temp.resolve("project-3.git"), outside.getParent());
        Path broken = Files.createSymbolicLink(temp.resolve("project-4.git"), temp.resolve("nowhere"));
        OwnedTree.delete(link);
        OwnedTree.delete(broken);
        OwnedTree.delete(temp.resolve("never-there"));
        assertFalse(Files.exists(link, LinkOption.NOFOLLOW_LINKS));
        assertFalse(Files.exists(broken, LinkOption.NOFOLLOW_LINKS));
        untouched();
    }

    /** 真的只读、真的目录联接。 */
    @Test @EnabledOnOs(OS.WINDOWS) void onWindowsReadOnlyFilesFoldersAndJunctionsGo() throws Exception {
        Files.getFileAttributeView(object.getParent(), DosFileAttributeView.class).setReadOnly(true);
        assertThrows(IOException.class, () -> Files.delete(object), "这台机器不拦只读文件，这个用例什么也没证明");
        Path inside = repo.resolve("junction"), whole = temp.resolve("project-3.git");
        junction(inside, outside.getParent());
        junction(whole, outside.getParent());

        assertFalse(OwnedTree.realDirectory(inside));
        OwnedTree.delete(repo);
        OwnedTree.delete(whole);

        assertFalse(Files.exists(repo, LinkOption.NOFOLLOW_LINKS));
        assertFalse(Files.exists(whole, LinkOption.NOFOLLOW_LINKS));
        untouched();
        // 临时目录由 JUnit 收拾
        for (Path file : new Path[]{outside, neighbour}) assertTrue(file.toFile().setWritable(true));
    }

    private static void junction(Path link, Path target) throws Exception {
        Process made = new ProcessBuilder("cmd", "/c", "mklink", "/J", link.toString(), target.toString()).redirectErrorStream(true).start();
        String output = new String(made.getInputStream().readAllBytes());
        assertEquals(0, made.waitFor(), output);
    }

    private void untouched() throws IOException {
        assertEquals("keep", Files.readString(outside));
        assertEquals("object", Files.readString(neighbour));
        for (Path file : new Path[]{outside, neighbour}) assertFalse(file.toFile().canWrite(), file + " 的只读被去掉了");
    }
}
