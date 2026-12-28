// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.version.objects;

import com.checkba.storage.ProjectStorageResolver;
import com.checkba.storage.StorageProperties;
import com.checkba.version.ProjectRepoService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** dev-board#2792, point 3: a stored large file shares its disk space with the project file where that is possible. */
class VersionObjectCloneTest {
    @TempDir Path root;
    private Path video;
    private byte[] first;
    private ProjectRepoService repo;
    private LocalVersionObjectStore store;

    @BeforeEach void project() throws Exception {
        video = Files.createDirectories(root.resolve("projects/7/证据 材料")).resolve("现场 录像.mp4");
        first = bytes(1, 300_000);
        Files.write(video, first);
        var props = new StorageProperties();
        props.getLocal().setRootPath(root.toString());
        repo = new ProjectRepoService(new ProjectStorageResolver(props, null));
        store = repo.objects();
    }

    /** Runs with the real system call on a Mac, and with the plain copy elsewhere: the promise is the same. */
    @Test void aVersionComesBackAfterTheOriginalWasChangedReplacedOrDeleted() throws Exception {
        String one = init();
        assertEquals(onApfs(), store.hasClones(7));

        try (var channel = Files.newByteChannel(video, StandardOpenOption.WRITE)) {   // changed in place
            channel.position(100_000).write(java.nio.ByteBuffer.wrap(bytes(2, 50_000)));
        }
        byte[] second = Files.readAllBytes(video);
        assertStored(one, first);
        String two = save();

        Path other = Files.write(root.resolve("other"), bytes(3, 200_000));           // replaced
        Files.move(other, video, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        assertStored(two, second);
        String three = save();

        Files.delete(video);                                                          // deleted
        save();
        assertStored(one, first);
        assertStored(two, second);
        assertStored(three, bytes(3, 200_000));
        assertEquals(3, store.list(7).size());
        for (var object : store.list(7)) store.verify(7, object);
        noLeftovers();
    }

    @Test void aLockedOrReadOnlyFileIsStoredAndItsObjectCanStillBeRemoved() throws Exception {
        assumeTrue(onApfs());
        Files.setPosixFilePermissions(video, PosixFilePermissions.fromString("r--r--r--"));
        assertEquals(0, new ProcessBuilder("/usr/bin/chflags", "uchg", video.toString()).start().waitFor());
        try {
            String one = init();
            assertTrue(store.hasClones(7));
            assertStored(one, first);
            noLeftovers();
            store.deleteProject(7);
            assertEquals(List.of(), store.list(7));
        } finally {
            new ProcessBuilder("/usr/bin/chflags", "nouchg", video.toString()).start().waitFor();
        }
        assertArrayEquals(first, Files.readAllBytes(video));
    }

    /** The clone is one moment of the file. The version is named after that moment, whatever happens next. */
    @Test void aFileThatChangesWhileItIsStoredGivesOneCompleteState() throws Exception {
        byte[] later = bytes(4, 1_200_000);   // also one digit longer in the pointer
        store.setClonerForTest((source, target) -> {
            Files.copy(source, target);
            Files.write(source, later);
            return true;
        });
        String one = init();
        byte[] stored = repo.readBlobAtCommit(7, one, name());
        assertTrue(java.util.Arrays.equals(first, stored) || java.util.Arrays.equals(later, stored),
                "the version must be one complete state of the file");
        for (var object : store.list(7)) store.verify(7, object);
        save();
        assertStored("HEAD", later);
    }

    /**
     * JGit reads a file several times while saving, and a program that keeps writing changes it before each of them.
     * The size changes between six and seven digits, in both orders, because it is part of what git keeps.
     */
    @Test void aFileThatKeepsChangingIsStoredAsOneCompleteState() throws Exception {
        String one = init();
        int[] sizes = {200_000, 1_200_000};
        for (int order = 0; order < 2; order++) {
            int start = order;
            var states = new java.util.ArrayList<byte[]>();
            store.setClonerForTest((source, target) -> {
                Files.copy(source, target);
                states.add(Files.readAllBytes(target));
                Files.write(source, bytes(100 * (start + 1) + states.size(), sizes[(start + states.size()) % 2]));
                return true;
            });
            Files.write(video, bytes(19 + start, sizes[start]));
            byte[] stored = repo.readBlobAtCommit(7, save(), name());
            assertTrue(states.size() > 1, "the file must really change between two reads");
            assertTrue(states.stream().anyMatch(s -> java.util.Arrays.equals(s, stored)),
                    "the version must be one complete state of the file");
            for (var object : store.list(7)) store.verify(7, object);

            store.setClonerForTest(FileCloner.SYSTEM);
            byte[] last = Files.readAllBytes(video);
            assertStored(save(), last);
        }
        assertStored(one, first);
    }

    /** Without JGit, which would hide a wrong name by reading the file a second time. */
    @Test void theNameOfACloneComesFromTheCloneNotFromTheOriginal() throws Exception {
        store.setClonerForTest((source, target) -> {
            Files.copy(source, target);
            Files.write(source, bytes(8, 310_000));
            return true;
        });
        var object = store.putFile(7, video, InputStream.nullInputStream());
        assertEquals(LocalVersionObjectStore.fingerprint(new java.io.ByteArrayInputStream(first)), object);
        store.verify(7, object);
    }

    /** The stored bytes do not follow the original, byte by byte on the disk and not only through git. */
    @Test void changingTheOriginalInPlaceDoesNotChangeTheStoredObject() throws Exception {
        for (FileCloner cloner : List.of(FileCloner.SYSTEM, (FileCloner) (source, target) -> false)) {
            Files.write(video, first);
            store.setClonerForTest(cloner);
            LocalVersionObjectStore.ObjectRef object;
            try (InputStream in = Files.newInputStream(video)) { object = store.putFile(7, video, in); }
            assertEquals(cloner == FileCloner.SYSTEM && onApfs(), store.hasClones(7));
            try (var channel = Files.newByteChannel(video, StandardOpenOption.WRITE)) {
                channel.write(java.nio.ByteBuffer.wrap(bytes(9, 300_000)));
            }
            assertFalse(java.util.Arrays.equals(first, Files.readAllBytes(video)));
            assertArrayEquals(first, Files.readAllBytes(store.path(7, object.sha256())));
            store.verify(7, object);
            store.deleteProject(7);
        }
    }

    @Test void withoutACloneTheFileIsCopiedAsBefore() throws Exception {
        FileCloner unavailable = (source, target) -> false;
        FileCloner failing = (source, target) -> {
            Files.write(target, new byte[]{1, 2, 3});   // half written, then an error
            throw new IOException("not supported here");
        };
        int seed = 10;
        for (FileCloner cloner : List.of(unavailable, failing)) {
            store.setClonerForTest(cloner);
            byte[] content = bytes(seed++, 250_000);
            Files.write(video, content);
            String version = repo.isInitialized(7) ? save() : init();
            assertStored(version, content);
            noLeftovers();
        }
        assertFalse(store.hasClones(7));
    }

    @Test void anotherDiskOrASymbolicLinkIsNeverCloned() throws Exception {
        Path target = root.resolve("target");
        Path link = Files.createSymbolicLink(root.resolve("link.mp4"), video);
        assertFalse(FileCloner.SYSTEM.clone(link, target));
        assertFalse(FileCloner.SYSTEM.clone(root.resolve("missing.mp4"), target));
        Path elsewhere = Path.of("/dev/null");
        if (Files.exists(elsewhere)) assertFalse(FileCloner.SYSTEM.clone(elsewhere, target));
        assertFalse(Files.exists(target));
    }

    /** What is on the disk right before the rename is what a crash at that moment leaves behind. */
    @Test void aCrashBeforeTheRenameLeavesNoObjectAndTheNextSaveIsComplete() throws Exception {
        String one = init();
        byte[] second = bytes(5, 260_000);
        Files.write(video, second);
        store.setClonerForTest((source, target) -> {
            Files.copy(source, target);
            throw new Crash();
        });
        assertThrows(Throwable.class, this::save);
        Path leftover = store.path(7, "0".repeat(64)).getParent().getParent().resolve(".incoming-crash.tmp");
        Files.write(leftover, java.util.Arrays.copyOf(second, 1000));   // a killed process cannot clean up
        assertEquals(one, repo.resolveRef(7, "HEAD"));
        assertEquals(1, store.list(7).size(), "an unfinished file is not an object");
        assertStored(one, first);

        store.setClonerForTest(FileCloner.SYSTEM);
        assertStored(save(), second);
        assertEquals(2, store.list(7).size());
    }

    @Test void aHistoricalVersionIsNeverTakenFromTheProjectFile() throws Exception {
        init();
        byte[] old = bytes(6, 100_000);
        boolean[] asked = {false};
        store.setClonerForTest((source, target) -> { asked[0] = true; return false; });
        try (var git = repo.open(7)) {
            VersionObjectFilters.insertSnapshot(git, name(), new java.io.ByteArrayInputStream(old));
        }
        assertFalse(asked[0]);
        store.verify(7, LocalVersionObjectStore.fingerprint(new java.io.ByteArrayInputStream(old)));
    }

    private static final class Crash extends Error {}

    private String init() throws Exception {
        repo.init(7, "Tester", "tester@example.test");
        return repo.resolveRef(7, "HEAD");
    }

    private String save() throws Exception { return repo.commitAll(7, "save", "auto", null, "Tester", "tester@example.test"); }

    private String name() { return "证据 材料/现场 录像.mp4"; }

    private void assertStored(String version, byte[] expected) throws Exception {
        assertArrayEquals(expected, repo.readBlobAtCommit(7, version, name()));
    }

    private void noLeftovers() throws Exception {
        try (var files = Files.walk(store.projectRoot(7))) {
            assertEquals(List.of(), files.filter(f -> f.getFileName().toString().startsWith(".incoming")).toList());
        }
    }

    private boolean onApfs() throws IOException { return "apfs".equals(Files.getFileStore(root).type()); }

    private static byte[] bytes(int seed, int size) {
        byte[] bytes = new byte[size];
        new Random(seed).nextBytes(bytes);
        return bytes;
    }
}
