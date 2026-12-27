// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.version;

import com.checkba.model.entity.Project;
import com.checkba.service.ProjectMemberService;
import com.checkba.service.ProjectService;
import com.checkba.storage.ProjectStorageResolver;
import com.checkba.storage.StorageProperties;
import com.checkba.version.VersionSpaceService.Phase;
import com.checkba.version.VersionSpaceService.ProblemKind;
import com.checkba.version.objects.LocalVersionObjectStore;
import com.checkba.version.objects.LocalVersionObjectStore.ObjectRef;
import com.checkba.version.objects.TestCloner;
import com.checkba.version.objects.TestDisk;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.locks.ReentrantLock;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * dev-board#2792: stored versions and unchanged project files share their disk space afterwards, and no version is
 * lost, wherever the work is interrupted. Made-up files only.
 */
class VersionSpaceServiceTest {
    private static final long USER = 3;
    @TempDir Path root;
    private final ProjectService projects = mock(ProjectService.class);
    private final ProjectMemberService members = mock(ProjectMemberService.class);
    private final ReentrantLock lock = new ReentrantLock();
    private final WorkSessionService sessions = mock(WorkSessionService.class);
    private ProjectRepoService repo;
    private LocalVersionObjectStore store;
    private VersionSpaceService service;
    /** "project commit path" to the bytes that must come back. */
    private final Map<String, byte[]> versions = new LinkedHashMap<>();

    /** Like the power going out: no clean-up code runs, and nothing catches it. */
    private static final class PowerCut extends Error {}

    @BeforeEach void project() throws Exception {
        doAnswer(call -> {
            lock.lock();
            try { call.getArgument(1, Runnable.class).run(); } finally { lock.unlock(); }
            return null;
        }).when(sessions).runLocked(anyLong(), any());
        when(members.hasReadPermission(anyLong(), eq(USER))).thenReturn(true);
        when(members.hasWritePermission(anyLong(), eq(USER))).thenReturn(true);
        var props = new StorageProperties();
        props.getLocal().setRootPath(root.toString());
        repo = new ProjectRepoService(new ProjectStorageResolver(props, null));
        store = repo.objects();
        TestCloner.off(store);   // stored as before clones existed: every file is there twice
        write(7, "证据/甲.mp4", bytes(1, 300_000));
        write(7, "证据/乙.mp4", bytes(2, 200_000));
        write(7, "证据/丙.mp4", bytes(3, 100_000));
        save(7);
        write(7, "证据/乙.mp4", bytes(4, 200_000));   // same size, other content: the old one is the only copy
        save(7);
        TestCloner.on(store, root);
        service = new VersionSpaceService(projects, repo, sessions, members);
    }

    @Test void onlyFilesThatAreAlsoStoredAreOffered() throws Exception {
        write(7, "证据/丙.mp4", bytes(9, 100_000));    // changed, not saved yet
        assertEquals(List.of(ref(bytes(1, 300_000)), ref(bytes(4, 200_000))).stream().map(ObjectRef::sha256).sorted().toList(),
                candidates(7).stream().map(c -> c.object().sha256()).sorted().toList());
        assertFalse(service.sharing().pending(7), "the check writes nothing");
    }

    @Test void afterwardsEveryVersionIsTheSameAndNothingIsOfferedAgain() throws Exception {
        var before = Files.readAttributes(object(bytes(2, 200_000)), "unix:ino");
        var outcome = release(7);
        assertEquals(600_000, outcome.bytes());
        assertEquals(List.of(), outcome.problems());
        assertAllVersions();
        assertEquals(4, store.list(7).size());
        assertEquals(before, Files.readAttributes(object(bytes(2, 200_000)), "unix:ino"), "the only copy is not touched");
        assertFalse(service.sharing().pending(7));
        assertTrue(store.hasClones(7));
        assertEquals(List.of(), candidates(7));

        // The project files go their own way afterwards.
        try (var channel = Files.newByteChannel(file(7, "证据/甲.mp4"), StandardOpenOption.WRITE)) {
            channel.position(1000).write(java.nio.ByteBuffer.wrap(bytes(5, 1000)));
        }
        write(7, "证据/乙.mp4", bytes(6, 10));
        Files.delete(file(7, "证据/丙.mp4"));
        assertAllVersions();
    }

    @Test void aFileThatWasStoredAsACloneIsNotOffered() throws Exception {
        write(7, "证据/丁.mp4", bytes(8, 50_000));
        save(7);
        assertFalse(candidates(7).stream().anyMatch(c -> c.object().size() == 50_000));
        // Copied elsewhere, as when the storage location is moved, the two no longer share.
        Path video = file(7, "证据/丁.mp4"), other = root.resolve("copy");
        Files.write(other, Files.readAllBytes(video));
        Files.move(other, video, StandardCopyOption.REPLACE_EXISTING);
        assertTrue(candidates(7).stream().anyMatch(c -> c.object().size() == 50_000));
    }

    /** Whatever the moment, the next start brings the run to an end and every version is there. */
    @ParameterizedTest
    @CsvSource({"cloned,1", "cloned,3", "kept,1", "kept,2", "replaced,1", "replaced,3", "checked,1", "deleted,1", "deleted,3"})
    void anInterruptionLosesNothing(String step, int time) throws Exception {
        cutPowerAt(step, time);
        assertThrows(PowerCut.class, () -> release(7));
        assertTrue(service.sharing().pending(7));
        assertAllVersions();
        restart();
        service.recover(7);
        assertAllVersions();
        assertEquals(4, store.list(7).size());
        assertFalse(service.sharing().pending(7));
        assertEquals(List.of(), status(7).problems());
    }

    /** The result of the first check is on the disk, but the copy went bad before the old one was deleted. */
    @Test void afterAnInterruptionBeforeDeletingEverythingIsCheckedAgain() throws Exception {
        cutPowerAt("checked", 1);
        assertThrows(PowerCut.class, () -> release(7));
        Files.write(object(bytes(1, 300_000)), bytes(66, 300_000));
        restart();
        service.recover(7);
        assertAllVersions();
        assertFalse(service.sharing().pending(7));
        assertEquals(ProblemKind.RESTORED, status(7).problems().get(0).kind());
    }

    @Test void whenTheCheckFailsEveryOldCopyGoesBack() throws Exception {
        var before = inodes();
        damageAfterReplacing();
        var outcome = release(7);
        assertEquals(0, outcome.bytes());
        assertEquals(List.of(ProblemKind.RESTORED), kinds(outcome));
        assertAllVersions();
        assertEquals(before, inodes(), "the very same files as before");
        assertFalse(service.sharing().pending(7));
    }

    @ParameterizedTest
    @CsvSource({"restoring,1", "put back,1", "put back,2", "put back,3"})
    void puttingBackCanBeInterruptedToo(String step, int time) throws Exception {
        var before = inodes();
        int[] seen = {0};
        service.sharing().onStep(name -> {
            damage(name);
            if (name.equals(step) && ++seen[0] == time) throw new PowerCut();
        });
        assertThrows(PowerCut.class, () -> release(7));
        assertTrue(service.sharing().restoring(7));
        restart();
        service.recover(7);
        assertAllVersions();
        assertEquals(before, inodes());
        assertFalse(service.sharing().pending(7));
    }

    @Test void puttingBackNeverReplacesAGoodCopyByABadOne() throws Exception {
        cutPowerAt("checked", 1);
        assertThrows(PowerCut.class, () -> release(7));
        String one = ref(bytes(1, 300_000)).sha256();
        Files.write(store.projectRoot(7).resolve("replaced").resolve(one), bytes(66, 300_000));   // the old copy is bad
        Files.write(object(bytes(3, 100_000)), bytes(67, 100_000));                               // forces putting back
        restart();
        service.recover(7);
        assertAllVersions();
    }

    @Test void aVersionSavedMeanwhileIsNoDifference() throws Exception {
        service.sharing().onStep(name -> {
            if (!name.equals("replaced") || versions.containsKey("later")) return;
            versions.put("later", null);
            try {
                write(7, "证据/新.mp4", bytes(10, 70_000));
                save(7);
            } catch (Exception e) { throw new IllegalStateException(e); }
        });
        var outcome = release(7);
        versions.remove("later");
        assertEquals(List.of(), outcome.problems());
        assertEquals(600_000, outcome.bytes());
        assertAllVersions();
        assertEquals(5, store.list(7).size());
    }

    @Test void aFileThatChangesMeanwhileIsLeftAlone() throws Exception {
        var found = candidates(7);
        byte[] later = bytes(11, 300_000);
        write(7, "证据/甲.mp4", later);
        var outcome = service.releaseProject(7, "甲案", found, () -> false);
        assertEquals(List.of(ProblemKind.SKIPPED), kinds(outcome));
        assertEquals(300_000, outcome.bytes());
        assertAllVersions();
        assertArrayEquals(later, Files.readAllBytes(file(7, "证据/甲.mp4")));
    }

    /** Another program writes to the file during the clone: first half old, second half new, same length. */
    @Test void aCloneThatIsHalfOldAndHalfNewNeverTakesThePlaceOfAVersion() throws Exception {
        var found = candidates(7);
        byte[] later = bytes(11, 300_000), mixed = bytes(1, 300_000);
        System.arraycopy(later, 150_000, mixed, 150_000, 150_000);
        Path video = file(7, "证据/甲.mp4");
        Object inode = Files.getAttribute(object(bytes(1, 300_000)), "unix:ino");
        int[] torn = {0};
        TestCloner.with(store, (source, target) -> {
            boolean half = source.equals(video);
            if (half) torn[0]++;
            Files.write(target, half ? mixed : Files.readAllBytes(source));
            return true;   // the project file itself is the old one again: only a look at the clone finds this
        });
        var outcome = service.releaseProject(7, "甲案", found, () -> false);
        assertEquals(1, torn[0]);
        assertEquals(List.of(ProblemKind.SKIPPED), kinds(outcome));
        assertEquals(300_000, outcome.bytes());
        assertEquals(inode, Files.getAttribute(object(bytes(1, 300_000)), "unix:ino"));
        assertAllVersions();
    }

    @Test void aDamagedVersionIsReportedAndNotReplaced() throws Exception {
        var found = candidates(7);
        byte[] bad = bytes(66, 300_000);
        Files.write(object(bytes(1, 300_000)), bad);
        var outcome = service.releaseProject(7, "甲案", found, () -> false);
        assertEquals(List.of(ProblemKind.DAMAGED), kinds(outcome));
        assertEquals(1, outcome.problems().get(0).count());
        assertEquals(300_000, outcome.bytes());
        assertArrayEquals(bad, Files.readAllBytes(object(bytes(1, 300_000))));
    }

    /** A clone arrives with the project file's mode, times and extended attributes. */
    @Test void theStoredFileKeepsItsOwnAttributes() throws Exception {
        Path stored = object(bytes(1, 300_000)), video = file(7, "证据/甲.mp4");
        boolean mac = System.getProperty("os.name").startsWith("Mac");
        if (mac) {
            run("/usr/bin/xattr", "-w", "com.example.old", "旧 值", stored.toString());
            run("/usr/bin/xattr", "-w", "com.example.current", "x", video.toString());
            run("/usr/bin/xattr", "-w", "com.example.old", "other", video.toString());
            run("/bin/chmod", "+a", "everyone deny delete", video.toString());
            run("/usr/bin/chflags", "hidden", video.toString());
        }
        Files.setLastModifiedTime(stored, FileTime.from(Instant.parse("2026-01-02T03:04:05Z")));
        Files.setPosixFilePermissions(stored, PosixFilePermissions.fromString("r--------"));
        Files.setPosixFilePermissions(video, PosixFilePermissions.fromString("rwxr-xr-x"));
        String before = mac ? run("/usr/bin/xattr", "-l", stored.toString()) : "";
        Object inode = Files.getAttribute(stored, "unix:ino");

        assertEquals(600_000, release(7).bytes());
        assertNotEquals(inode, Files.getAttribute(stored, "unix:ino"));
        assertEquals("r--------", PosixFilePermissions.toString(Files.getPosixFilePermissions(stored)));
        assertEquals(Instant.parse("2026-01-02T03:04:05Z"), Files.getLastModifiedTime(stored).toInstant());
        if (mac) {
            assertEquals(before, run("/usr/bin/xattr", "-l", stored.toString()));
            assertEquals(1, run("/bin/ls", "-lde", stored.toString()).lines().count(), "no access list");
            assertFalse(run("/bin/ls", "-ldO", stored.toString()).contains("hidden"));
            assertTrue(run("/bin/ls", "-ldO", video.toString()).contains("hidden"), "the project file is only read");
            run("/bin/chmod", "-N", video.toString());
        }
        assertEquals("rwxr-xr-x", PosixFilePermissions.toString(Files.getPosixFilePermissions(video)));
        assertAllVersions();
    }

    /** dev-board#2792, #2747: the nightly work and everything that reads the store leave the old copies alone. */
    @Test void keptCopiesAreNeitherObjectsNorGarbage() throws Exception {
        long usage = store.usageBytes(7), onDisk = repo.diskUsageBytes(7);
        var list = List.copyOf(store.list(7));
        cutPowerAt("checked", 1);
        assertThrows(PowerCut.class, () -> release(7));
        Path kept = store.projectRoot(7).resolve("replaced");
        for (String name : service.sharing().kept(7)) {
            Files.setLastModifiedTime(kept.resolve(name), FileTime.from(Instant.parse("2020-01-01T00:00:00Z")));
        }
        assertEquals(3, service.sharing().kept(7).size());
        assertTrue(Math.abs(repo.diskUsageBytes(7) - onDisk) < 100_000, "the old copies are 700,000 bytes");

        repo.gc(7);
        repo.gc(7);
        assertEquals(3, service.sharing().kept(7).size());
        assertEquals(usage, store.usageBytes(7));
        assertEquals(java.util.Set.copyOf(list), java.util.Set.copyOf(store.list(7)));
        assertEquals(List.of(7L), store.projectIds());
        restart();
        service.recover(7);
        assertAllVersions();
    }

    @Test void deletingTheHistoryMeanwhileStopsTheRun() throws Exception {
        service.sharing().onStep(name -> {
            if (name.equals("replaced") && repo.isInitialized(7)) sessions.runLocked(7, () -> repo.deleteRepository(7));
        });
        var outcome = release(7);
        assertEquals(new VersionSpaceService.Outcome(0, List.of()), outcome);
        assertFalse(Files.exists(store.projectRoot(7)));
        assertArrayEquals(bytes(1, 300_000), Files.readAllBytes(file(7, "证据/甲.mp4")));
    }

    @Test void whereCloningIsImpossibleNothingIsOfferedAndNothingChanges() throws Exception {
        TestCloner.off(store);
        assertFalse(status(7).available());
        var before = inodes();
        assertEquals(0, release(7).bytes());
        assertEquals(before, inodes());
        assertFalse(service.sharing().pending(7));
        TestCloner.on(store, root);
        assertTrue(status(7).available());
    }

    @Test void oneProjectDoesNotTouchTheOther() throws Exception {
        TestCloner.off(store);
        write(8, "庭审.mp4", bytes(1, 300_000));
        save(8);
        TestCloner.on(store, root);
        Object other = Files.getAttribute(store.path(8, ref(bytes(1, 300_000)).sha256()), "unix:ino");
        release(7);
        assertEquals(other, Files.getAttribute(store.path(8, ref(bytes(1, 300_000)).sha256()), "unix:ino"));
        assertEquals(300_000, release(8).bytes());
        assertAllVersions();
    }

    /** The whole way as Settings goes it: check, look at the number, release. */
    @Test void checkThenReleaseThenDone() throws Exception {
        TestCloner.off(store);
        write(8, "庭审.mp4", bytes(12, 900_000));
        save(8);
        TestCloner.on(store, root);
        var list = List.of(named(7, "甲案"), named(8, "乙案"), named(9, "空"));
        when(projects.getUserProjects(USER)).thenReturn(list);

        assertEquals(Phase.IDLE, service.status(USER).phase());
        assertEquals(Phase.IDLE, service.release(USER).phase(), "nothing starts without a check");
        service.check(USER);
        var checked = finished();
        assertEquals(Phase.CHECKED, checked.phase());
        assertEquals(1_500_000, checked.bytes());
        assertEquals(List.of("乙案", "甲案"), checked.projects().stream().map(VersionSpaceService.ProjectSpace::name).toList());

        service.release(USER);
        var done = finished();
        assertEquals(Phase.DONE, done.phase());
        assertEquals(1_500_000, done.bytes());
        assertEquals(List.of(), done.problems());
        assertAllVersions();
        service.check(USER);
        assertEquals(0, finished().bytes());
    }

    @Test void stoppingBringsTheCurrentProjectToAnEnd() throws Exception {
        var list = List.of(named(7, "甲案"));
        when(projects.getUserProjects(USER)).thenReturn(list);
        service.check(USER);
        finished();
        service.sharing().onStep(name -> { if (name.equals("replaced")) service.stop(USER); });
        service.release(USER);
        var done = finished();
        assertEquals(Phase.DONE, done.phase());
        assertTrue(done.bytes() > 0 && done.bytes() < 600_000);
        assertFalse(service.sharing().pending(7));
        assertAllVersions();
    }

    @Test void anInterruptedRunIsFinishedWhenTheAppStarts() throws Exception {
        cutPowerAt("replaced", 2);
        assertThrows(PowerCut.class, () -> release(7));
        restart();
        service.finishInterruptedRuns();
        for (int i = 0; i < 500 && service.sharing().pending(7); i++) Thread.sleep(10);
        assertFalse(service.sharing().pending(7));
        assertAllVersions();
    }

    // ---------------------------------------------------------------- what is written down never allows a deletion

    @Test void anUnknownStateInTheRecordDoesNotAllowDeleting() throws Exception {
        badRecordAndBadCopy(record -> record.replace(" ok", " unknown"));
    }

    @Test void anEmptyRecordDoesNotAllowDeleting() throws Exception {
        badRecordAndBadCopy(record -> "awd-replaced 1\nend\n");
    }

    @Test void okTurnedIntoBadDoesNotAllowDeleting() throws Exception {
        badRecordAndBadCopy(record -> record.replace(" ok", " bad"));
    }

    /** Interrupted before deleting; then the record, one new copy and its project file all change. */
    private void badRecordAndBadCopy(java.util.function.UnaryOperator<String> change) throws Exception {
        cutPowerAt("checked", 1);
        assertThrows(PowerCut.class, () -> release(7));
        Path record = store.projectRoot(7).resolve("replaced/baseline");
        String before = Files.readString(record);
        Files.writeString(record, change.apply(before));
        assertNotEquals(before, Files.readString(record));
        Files.write(object(bytes(1, 300_000)), bytes(66, 300_000));
        write(7, "证据/甲.mp4", bytes(88, 300_000));
        restart();
        service.recover(7);
        assertAllVersions();
        assertFalse(service.sharing().pending(7));
        assertEquals(ProblemKind.RESTORED, status(7).problems().get(0).kind());
    }

    /** Whichever line is missing, and also when nothing else is wrong: the old copies go back. */
    @Test void aRecordWithAMissingLineIsABadRecord() throws Exception {
        for (int missing = 0, lines = 1; missing < lines; missing++) {
            restart();
            var before = inodes();
            cutPowerAt("checked", 1);
            assertThrows(PowerCut.class, () -> release(7));
            Path record = store.projectRoot(7).resolve("replaced/baseline");
            List<String> text = new ArrayList<>(Files.readAllLines(record));
            lines = text.size();
            assertTrue(lines >= 6, "header, commits, four objects");
            text.remove(missing);
            Files.write(record, text);
            restart();
            service.recover(7);
            assertAllVersions();
            assertEquals(before, inodes(), "line " + missing);
            assertEquals(ProblemKind.RESTORED, status(7).problems().get(0).kind());
        }
    }

    @Test void aCopyThatGoesBadAfterTheCheckDoesNotCostTheOldOne() throws Exception {
        service.sharing().onStep(name -> {
            if (!name.equals("checked")) return;
            try {
                Files.write(object(bytes(1, 300_000)), bytes(66, 300_000));
                write(7, "证据/甲.mp4", bytes(88, 300_000));
            } catch (IOException e) { throw new IllegalStateException(e); }
        });
        assertEquals(List.of(ProblemKind.RESTORED), kinds(release(7)));
        assertAllVersions();
        assertFalse(service.sharing().pending(7));
    }

    @Test void theCreationTimeStaysTheSame() throws Exception {
        assumeTrue(System.getProperty("os.name").startsWith("Mac"), "other systems cannot set it");
        Path stored = object(bytes(1, 300_000)), other = object(bytes(3, 100_000));
        Files.setAttribute(stored, "basic:creationTime", FileTime.from(Instant.parse("2020-01-02T03:04:05Z")));
        Object first = Files.getAttribute(stored, "basic:creationTime"), second = Files.getAttribute(other, "basic:creationTime");
        assertEquals(600_000, release(7).bytes());
        assertEquals(first, Files.getAttribute(stored, "basic:creationTime"));
        assertEquals(second, Files.getAttribute(other, "basic:creationTime"));
    }

    @Test void theNumberSaysUpToAfterAnInterruptionToo() throws Exception {
        TestCloner.off(store);
        assertFalse(store.hasClones(7));
        TestCloner.on(store, root);
        boolean[] marked = {false};
        service.sharing().onStep(name -> {
            if (name.equals("kept")) marked[0] = store.hasClones(7);   // the first clone is not in place yet
            if (name.equals("replaced")) throw new PowerCut();
        });
        assertThrows(PowerCut.class, () -> release(7));
        assertTrue(marked[0]);
        restart();
        service.recover(7);
        assertTrue(store.hasClones(7));
        assertAllVersions();
    }

    /** Reading a file that is only in iCloud would download it. */
    @Test void aFileThatIsOnlyInTheCloudIsNeitherOfferedNorTouched() throws Exception {
        var found = candidates(7);
        repo.setICloudFileMaterializerForTest(new ICloudFileMaterializer(true, (command, seconds) ->
                new com.checkba.service.optimizer.ProcessRunner.Result(0, command.get(1).endsWith("甲.mp4") ? command.get(1) + "\n" : "", "")));
        assertFalse(candidates(7).stream().anyMatch(c -> c.file().endsWith("甲.mp4")));
        assertEquals(2, candidates(7).size());
        Object inode = Files.getAttribute(object(bytes(1, 300_000)), "unix:ino");
        var outcome = service.releaseProject(7, "甲案", found, () -> false);
        assertEquals(List.of(ProblemKind.SKIPPED), kinds(outcome));
        assertEquals(300_000, outcome.bytes());
        assertEquals(inode, Files.getAttribute(object(bytes(1, 300_000)), "unix:ino"));
    }

    /** A correct checksum does not make a wrong record right. */
    @ParameterizedTest
    @ValueSource(strings = {"unknown state", "same object twice", "same object with two sizes", "same commit twice", "unknown line", "other version"})
    void aRecordThatContradictsItselfIsABadRecord(String what) throws Exception {
        var before = inodes();
        cutPowerAt("checked", 1);
        assertThrows(PowerCut.class, () -> release(7));
        Path record = store.projectRoot(7).resolve("replaced/baseline");
        List<String> text = new ArrayList<>(Files.readAllLines(record));
        text.remove(text.size() - 1);
        String object = text.get(text.size() - 1), commit = text.get(1);
        assertTrue(object.startsWith("object ") && commit.startsWith("tip "));
        switch (what) {
            case "unknown state" -> text.set(text.size() - 1, object.replace(" ok", " fine"));
            case "same object twice" -> text.add(object);
            case "same object with two sizes" -> text.add(object.replace(" ok", "0 ok"));
            case "same commit twice" -> text.add(2, commit);
            case "unknown line" -> text.add("");
            default -> text.set(0, "awd-replaced 1");
        }
        String all = String.join("\n", text) + "\n";
        Files.writeString(record, all + "sum " + ref(all.getBytes(java.nio.charset.StandardCharsets.UTF_8)).sha256() + "\n");
        restart();
        assertThrows(IOException.class, () -> service.sharing().baseline(7));
        service.recover(7);
        assertAllVersions();
        assertEquals(before, inodes());
        assertFalse(service.sharing().pending(7));
    }

    /** A file that was never replaced is missing afterwards: each replaced one is fine by itself, still all go back. */
    @Test void aFileThatIsMissingElsewherePutsEverythingBackToo() throws Exception {
        var before = inodes();
        Path onlyCopy = object(bytes(2, 200_000));
        service.sharing().onStep(name -> { if (name.equals("replaced")) onlyCopy.toFile().delete(); });
        var outcome = release(7);
        assertEquals(List.of(ProblemKind.RESTORED), kinds(outcome));
        assertEquals(0, outcome.bytes());
        before.remove(ref(bytes(2, 200_000)).sha256());
        assertEquals(before, inodes());
        assertFalse(service.sharing().pending(7));
    }

    @Test void theSameAfterAnInterruption() throws Exception {
        var before = inodes();
        cutPowerAt("checked", 1);
        assertThrows(PowerCut.class, () -> release(7));
        Files.delete(object(bytes(2, 200_000)));
        restart();
        service.recover(7);
        assertEquals(ProblemKind.RESTORED, status(7).problems().get(0).kind());
        before.remove(ref(bytes(2, 200_000)).sha256());
        assertEquals(before, inodes());
        assertFalse(service.sharing().pending(7));
    }

    // ---------------------------------------------------------------- what has to be on the disk before the next step

    @Test void nothingIsReplacedOrDeletedBeforeTheStepBeforeIsOnTheDisk() throws Exception {
        List<String> events = new ArrayList<>();
        Path home = store.projectRoot(7);
        String one = service.candidates(7, () -> false).get(0).object().sha256();
        TestDisk.on(service.sharing(), path -> events.add("force " + home.relativize(path)));
        service.sharing().onStep(events::add);
        release(7);

        assertEquals(List.of("force replaced/reserve", "force replaced/baseline.tmp", "force replaced", "force ",
                "cloned", "force replaced/" + one + ".new", "force ", "force replaced", "kept",
                "force sha256/" + one.substring(0, 2), "replaced"), events.subList(0, 11));
        int checked = events.indexOf("checked");
        assertEquals(List.of("force replaced/checked", "force replaced"), events.subList(checked - 2, checked));
        assertEquals("force ", events.get(events.size() - 1));
    }

    @Test void whatIsPutBackIsOnTheDiskBeforeItCounts() throws Exception {
        List<String> events = new ArrayList<>();
        Path home = store.projectRoot(7);
        TestDisk.on(service.sharing(), path -> events.add("force " + home.relativize(path)));
        service.sharing().onStep(name -> { damage(name); events.add(name); });
        release(7);
        int restoring = events.indexOf("restoring");
        assertEquals(List.of("force replaced/restoring", "force replaced"), events.subList(restoring - 2, restoring));
        int back = events.lastIndexOf("put back");
        assertEquals("force sha256", events.get(back + 1));
        assertTrue(events.stream().skip(back + 2).filter(e -> e.startsWith("force sha256/")).count() > 0, events.toString());
        assertEquals("force ", events.get(events.size() - 1), "the notes are removed last");
    }

    // ---------------------------------------------------------------- a full disk

    private static final IOException FULL = new java.nio.file.FileSystemException("x", null, "No space left on device");

    @Test void theReserveIsRealSpaceAndIsGoneAfterwards() throws Exception {
        Path reserve = store.projectRoot(7).resolve("replaced/reserve");
        long[] seen = {0};
        long usage = repo.diskUsageBytes(7);
        service.sharing().onStep(name -> {
            if (!name.equals("cloned") || seen[0] > 0) return;
            try {
                seen[0] = 512 * ((Number) Files.getAttribute(reserve, "unix:blocks")).longValue();
                assertTrue(Math.abs(repo.diskUsageBytes(7) - usage) < 1_000_000, "not part of the space used");
            } catch (UnsupportedOperationException | IllegalArgumentException e) {
                seen[0] = reserve.toFile().length();
            } catch (IOException e) { throw new IllegalStateException(e); }
        });
        assertEquals(600_000, release(7).bytes());
        assertTrue(seen[0] >= TestDisk.RESERVE_BYTES, "occupied: " + seen[0]);
        assertFalse(Files.exists(reserve.getParent()));
    }

    @Test void withoutRoomForTheReserveNothingStarts() throws Exception {
        var before = inodes();
        TestDisk.on(service.sharing(), path -> { if (path.endsWith("reserve")) throw FULL; });
        var outcome = release(7);
        assertEquals(List.of(ProblemKind.NO_ROOM), kinds(outcome));
        assertEquals(0, outcome.bytes());
        assertEquals(before, inodes());
        assertFalse(service.sharing().pending(7), "nothing is left behind");
    }

    @Test void aReserveLeftByAnInterruptionGoesAtTheNextStart() throws Exception {
        TestDisk.on(service.sharing(), path -> { if (path.endsWith("baseline.tmp")) throw new PowerCut(); });
        assertThrows(PowerCut.class, () -> release(7));
        assertTrue(Files.exists(store.projectRoot(7).resolve("replaced/reserve")));
        restart();
        service.recover(7);
        assertFalse(service.sharing().pending(7));
        assertAllVersions();
    }

    @Test void onAFullDiskTheReserveIsGivenUpAndEverythingGoesBack() throws Exception {
        var before = inodes();
        Path reserve = store.projectRoot(7).resolve("replaced/reserve");
        int[] refused = {0};
        damageAfterReplacing();
        TestDisk.on(service.sharing(), path -> {
            if (path.endsWith("restoring") && Files.exists(reserve)) { refused[0]++; throw FULL; }
        });
        assertEquals(List.of(ProblemKind.RESTORED), kinds(release(7)));
        assertEquals(1, refused[0]);
        assertAllVersions();
        assertEquals(before, inodes());
        assertFalse(service.sharing().pending(7));
    }

    /** The disk is full either before the first old copy is back or after the last one. */
    @ParameterizedTest
    @ValueSource(strings = {"replaced/restoring", "sha256"})
    void whenEvenTheReserveIsNotEnoughItGoesOnByItselfOnceThereIsSpace(String where) throws Exception {
        var before = inodes();
        boolean[] full = {true};
        damageAfterReplacing();
        TestDisk.on(service.sharing(), path -> { if (full[0] && path.toString().contains(where)
                && Files.exists(store.projectRoot(7).resolve("replaced/restoring"))) throw FULL; });
        assertEquals(List.of(ProblemKind.DISK_FULL), kinds(release(7)));
        assertEquals(ProblemKind.DISK_FULL, status(7).problems().get(0).kind());
        assertTrue(service.sharing().pending(7));
        if (!where.equals("sha256")) assertEquals(3, service.sharing().kept(7).size(), "all still kept");

        service.retryMillis = 20;
        service.finishInterruptedRuns();   // the app is still running; nobody does anything
        Thread.sleep(200);
        assertEquals(List.of(ProblemKind.DISK_FULL), status(7).problems().stream().map(VersionSpaceService.Problem::kind).toList());
        full[0] = false;
        for (int i = 0; i < 500 && status(7).problems().get(0).kind() == ProblemKind.DISK_FULL; i++) Thread.sleep(10);
        assertEquals(ProblemKind.RESTORED, status(7).problems().get(0).kind());
        assertAllVersions();
        assertEquals(before, inodes());
        assertFalse(service.sharing().pending(7));
    }

    // ---------------------------------------------------------------- who may see and change what

    @Test void aClientSeesNothingAndCannotStartAnything() throws Exception {
        when(members.isClient(7L, USER)).thenReturn(true);
        nothingCanBeStarted(false);
    }

    @Test void aReadOnlyMemberSeesTheNameButCannotStartAnything() throws Exception {
        when(members.hasWritePermission(7L, USER)).thenReturn(false);
        nothingCanBeStarted(true);
    }

    private void nothingCanBeStarted(boolean seesName) throws Exception {
        cutPowerAt("checked", 1);
        assertThrows(PowerCut.class, () -> release(7));
        Files.write(object(bytes(1, 300_000)), bytes(66, 300_000));
        restart();
        service.recover(7);   // leaves a message with the name of the project
        var before = inodes();
        var space = status(7);
        assertEquals(seesName ? List.of("甲案") : List.of(), space.problems().stream().map(VersionSpaceService.Problem::name).toList());
        assertFalse(space.available());
        service.check(USER);
        assertEquals(0, finished().bytes());
        service.release(USER);
        assertEquals(List.of(), finished().projects());
        assertEquals(before, inodes());
    }

    @Test void whoIsRemovedAfterTheCheckSeesAndChangesNothing() throws Exception {
        assertTrue(status(7).available());
        service.check(USER);
        assertEquals(600_000, finished().bytes());
        var before = inodes();
        when(members.hasReadPermission(7L, USER)).thenReturn(false);
        var space = service.status(USER);
        assertEquals(List.of(), space.projects());
        assertEquals(0, space.bytes());
        service.release(USER);
        finished();
        assertEquals(before, inodes());
    }

    /** Rights taken away after the list was made and before the project's turn: its files are not read any more. */
    @Test void whoIsRemovedDuringTheCheckHasTheNextProjectLeftOut() throws Exception {
        TestCloner.off(store);
        write(8, "庭审.mp4", bytes(12, 900_000));
        save(8);
        TestCloner.on(store, root);
        var list = List.of(named(7, "甲案"), named(8, "乙案"));
        when(projects.getUserProjects(USER)).thenReturn(list);
        var asked = new java.util.concurrent.atomic.AtomicInteger();
        when(members.hasWritePermission(8L, USER)).thenAnswer(call ->
                !Thread.currentThread().getName().equals("version-space") || asked.incrementAndGet() == 1);
        service.check(USER);
        var checked = finished();
        assertEquals(Phase.CHECKED, checked.phase());
        assertEquals(List.of("甲案"), checked.projects().stream().map(VersionSpaceService.ProjectSpace::name).toList());
        assertEquals(600_000, checked.bytes());
        assertEquals(2, asked.get());
    }

    /** Removed from both projects while the first one is being worked on: that one is finished, the other not begun. */
    @Test void whoIsRemovedMeanwhileLeavesNothingHalfDone() throws Exception {
        TestCloner.off(store);
        write(8, "庭审.mp4", bytes(12, 900_000));
        save(8);
        TestCloner.on(store, root);
        var list = List.of(named(7, "甲案"), named(8, "乙案"));
        when(projects.getUserProjects(USER)).thenReturn(list);
        Object other = Files.getAttribute(store.path(8, ref(bytes(12, 900_000)).sha256()), "unix:ino");
        service.check(USER);
        assertEquals(1_500_000, finished().bytes());
        service.sharing().onStep(name -> {
            if (name.equals("replaced")) when(members.hasReadPermission(anyLong(), eq(USER))).thenReturn(false);
        });
        service.release(USER);
        var done = finished();
        assertEquals(600_000, done.bytes());
        assertEquals(List.of(), done.projects());
        assertEquals(List.of(), done.problems());
        assertFalse(service.sharing().pending(7));
        assertFalse(service.sharing().pending(8));
        assertEquals(other, Files.getAttribute(store.path(8, ref(bytes(12, 900_000)).sha256()), "unix:ino"));
        assertAllVersions();
    }

    // ---------------------------------------------------------------- helpers

    private void cutPowerAt(String step, int time) {
        int[] seen = {0};
        service.sharing().onStep(name -> { if (name.equals(step) && ++seen[0] == time) throw new PowerCut(); });
    }

    private int replacements;

    private void damageAfterReplacing() { service.sharing().onStep(this::damage); }

    /** After the third and last replacement, one of the new copies turns out to be bad. */
    private void damage(String step) {
        if (!step.equals("replaced") || ++replacements != 3) return;
        try { Files.write(object(bytes(3, 100_000)), bytes(66, 100_000)); } catch (IOException e) { throw new IllegalStateException(e); }
    }

    private void restart() { service = new VersionSpaceService(projects, repo, sessions, members); }

    private List<VersionSpaceService.Candidate> candidates(long project) throws IOException {
        return service.candidates(project, () -> false);
    }

    private VersionSpaceService.Outcome release(long project) throws IOException {
        return service.releaseProject(project, "甲案", candidates(project), () -> false);
    }

    private VersionSpaceService.Space status(long project) {
        var list = List.of(named(project, "甲案"));
        when(projects.getUserProjects(USER)).thenReturn(list);
        return service.status(USER);
    }

    private VersionSpaceService.Space finished() throws InterruptedException {
        for (int i = 0; i < 1500; i++) {
            var space = service.status(USER);
            if (space.phase() != Phase.CHECKING && space.phase() != Phase.RELEASING) return space;
            Thread.sleep(10);
        }
        return fail("did not finish");
    }

    private static List<ProblemKind> kinds(VersionSpaceService.Outcome outcome) {
        return outcome.problems().stream().map(VersionSpaceService.Problem::kind).toList();
    }

    private Map<String, Object> inodes() throws IOException {
        Map<String, Object> result = new java.util.TreeMap<>();
        for (var object : store.list(7)) result.put(object.sha256(), Files.getAttribute(store.path(7, object.sha256()), "unix:ino"));
        return result;
    }

    private Path object(byte[] content) throws IOException { return store.path(7, ref(content).sha256()); }

    private static ObjectRef ref(byte[] content) {
        try { return LocalVersionObjectStore.fingerprint(new ByteArrayInputStream(content)); }
        catch (IOException e) { throw new IllegalStateException(e); }
    }

    private Path file(long project, String name) { return root.resolve("projects/" + project).resolve(name); }

    private void write(long project, String name, byte[] content) throws IOException {
        Files.createDirectories(file(project, name).getParent());
        Files.write(file(project, name), content);
    }

    /** Saves a version and remembers what each of its files must give back. */
    private void save(long project) throws Exception {
        if (repo.isInitialized(project)) repo.commitAll(project, "保存", "auto", null, "Tester", "tester@example.test");
        else repo.init(project, "Tester", "tester@example.test");
        String commit = repo.resolveRef(project, "HEAD");
        try (var files = Files.walk(root.resolve("projects/" + project))) {
            for (Path file : files.filter(f -> f.toString().endsWith(".mp4")).toList()) {
                versions.put(project + "\n" + commit + "\n" + root.resolve("projects/" + project).relativize(file), Files.readAllBytes(file));
            }
        }
    }

    private void assertAllVersions() {
        for (var version : versions.entrySet()) {
            String[] key = version.getKey().split("\n");
            assertArrayEquals(version.getValue(), repo.readBlobAtCommit(Long.parseLong(key[0]), key[1], key[2]), version.getKey());
        }
    }

    private static Project named(long id, String name) {
        Project project = new Project();
        project.setId(id);
        project.setName(name);
        return project;
    }

    private static byte[] bytes(int seed, int size) {
        byte[] bytes = new byte[size];
        new Random(seed).nextBytes(bytes);
        return bytes;
    }

    private static String run(String... command) throws Exception {
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String out = new String(process.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        assertEquals(0, process.waitFor(), out);
        return out;
    }
}
