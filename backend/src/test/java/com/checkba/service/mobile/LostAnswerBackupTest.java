// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.mobile;

import com.checkba.model.entity.HandDeletedFile;
import com.checkba.model.entity.MobileFileBackup;
import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.*;
import jakarta.servlet.*;
import jakarta.servlet.http.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.ContentCachingResponseWrapper;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** dev-board#3198: the cloud stored the copy, only its answer was lost (502). The next run must not make a second one. */
class LostAnswerBackupTest extends DesktopBackupFixture {
    @Autowired MobileProjectManifestRepository manifests;
    @Autowired MobileProjectDirRepository directories;
    static final AtomicBoolean LOSE_NEXT = new AtomicBoolean();
    static final AtomicInteger PUTS = new AtomicInteger();

    @TestConfiguration(proxyBeanMethods = false)
    static class LostAnswers {
        @Bean Filter loseAnAnswer() {
            return new OncePerRequestFilter() {
                @Override protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                        throws ServletException, IOException {
                    if (!"PUT".equals(request.getMethod()) || !request.getRequestURI().endsWith("/api/mobile/backup/files")) {
                        chain.doFilter(request, response);
                        return;
                    }
                    PUTS.incrementAndGet();
                    if (!LOSE_NEXT.compareAndSet(true, false)) { chain.doFilter(request, response); return; }
                    var handled = new ContentCachingResponseWrapper(response);
                    chain.doFilter(request, handled);
                    assertEquals(200, handled.getStatus());
                    response.reset();
                    response.setStatus(502);
                }
            };
        }
    }

    private void change(Desktop desktop, ProjectFile file, String content) throws Exception {
        Files.writeString(desktop.home.resolve(file.getFilePath()), content);
        file.setFileSize(Files.size(desktop.home.resolve(file.getFilePath())));
    }

    private static List<MobileFileBackup> current(Desktop desktop) {
        return desktop.rows().stream().filter(row -> !row.isPendingDeletion()).toList();
    }

    @Test void aStoredCopyWhoseAnswerWasLostIsNotSentOrKeptTwice() throws Exception {
        Desktop desktop = new Desktop(1);
        ProjectFile file = desktop.tree.get(0);
        change(desktop, file, "synthetic, second version");
        PUTS.set(0); LOSE_NEXT.set(true);
        desktop.worker.syncFileBackups();
        assertFalse(LOSE_NEXT.get(), "the answer really was lost");
        assertEquals(1, PUTS.get());
        desktop.worker.syncFileBackups();
        assertEquals(1, PUTS.get(), "the next run finds the copy in the cloud");
        service.cleanDeleted();
        assertEquals(1, desktop.rows().size());
        assertEquals(1, current(desktop).size());
        assertEquals(Map.of("exhibit-1.pdf", "synthetic, second version"), desktop.onPhone());
        assertEquals((long) file.getFileSize(), quota.usedBytes(desktop.userId));
    }

    @Test void aChangeMadeAfterTheLostAnswerWins() throws Exception {
        Desktop desktop = new Desktop(1);
        ProjectFile file = desktop.tree.get(0);
        change(desktop, file, "second");
        LOSE_NEXT.set(true);
        desktop.worker.syncFileBackups();
        change(desktop, file, "the third version");
        desktop.worker.syncFileBackups();
        service.cleanDeleted();
        assertEquals(1, current(desktop).size());
        assertEquals(Map.of("exhibit-1.pdf", "the third version"), desktop.onPhone());
        assertEquals((long) file.getFileSize(), quota.usedBytes(desktop.userId));
    }

    @Test void theSameBytesSentTwiceCountOnce() throws Exception {
        Desktop desktop = new Desktop(1);
        ProjectFile file = desktop.tree.get(0);
        byte[] content = "sent twice".getBytes(StandardCharsets.UTF_8);
        String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
        for (int i = 0; i < 2; i++) service.put(desktop.userId, desktop.device, "42", file.getId().toString(), file.getUid(),
                file.getName(), file.getName(), null, sha, new ByteArrayInputStream(content), content.length);
        assertEquals(1, current(desktop).size());
        service.cleanDeleted();
        assertEquals(1, desktop.rows().size());
        assertEquals((long) content.length, quota.usedBytes(desktop.userId));
    }

    /** A copy as the desktop read it at {@code readAt}, reaching the cloud only now: refused, and never told it is stored. */
    private void arrivesLate(Desktop desktop, String fileId, String uid, String name, String content, Instant readAt) throws Exception {
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        assertThrows(OlderSourceException.class, () -> service.put(desktop.userId, desktop.device, "42", fileId, uid, name, name,
                null, sha, new ByteArrayInputStream(bytes), bytes.length, readAt));
        service.cleanDeleted();
    }

    private static Map<String, Object> listed(ProjectFile file) {
        return Map.of("id", file.getId().toString(), "uid", file.getUid(), "name", file.getName(), "path", file.getName());
    }

    /** The question asked about it: does an old list make the cloud drop a new file, or another computer delete one? */
    @Test void anOldFileListArrivingLateRemovesNothingAnywhere() throws Exception {
        Desktop desktop = new Desktop(1), other = new Desktop(2);
        Instant before = Instant.now();
        List<Map<String, Object>> oldList = List.of(listed(desktop.tree.get(0)));
        Thread.sleep(5);
        desktop.add(2, UUID.randomUUID().toString(), "new.pdf", "synthetic, new");
        desktop.tree.get(0).setAiBlocked(true);
        desktop.worker.syncFileBackups();
        Map<String, String> phone = desktop.onPhone(), otherPhone = other.onPhone();
        assertEquals(Set.of("exhibit-1.pdf", "new.pdf"), phone.keySet());

        assertThrows(OlderSourceException.class, () -> service.manifest(desktop.userId, desktop.device, "42", oldList, 1, before));
        service.cleanDeleted();

        assertEquals(phone, desktop.onPhone());
        assertEquals(2, current(desktop).size());
        assertTrue(desktop.rows().stream().allMatch(row -> !row.isPendingDeletion() && bytesExist(row)));
        assertEquals(Set.of(desktop.tree.get(0).getUid()), service.aiBlockedUids(desktop.userId, desktop.device, "42"),
                "a file just kept from the AI stays kept from it");
        // An older desktop sends no time: its list replaces the stored one, but still removes no copy
        service.manifest(desktop.userId, desktop.device, "42", oldList, 1);
        service.cleanDeleted();
        assertEquals(phone, desktop.onPhone());
        desktop.worker.syncFileBackups(); other.worker.syncFileBackups();
        for (Desktop computer : List.of(desktop, other)) for (ProjectFile file : computer.tree)
            assertTrue(Files.exists(computer.home.resolve(file.getFilePath())), "no computer deletes its own file");
        assertEquals(otherPhone, other.onPhone());
        assertEquals(phone, desktop.onPhone());
    }

    @Test void anOldCopyArrivingLateDoesNotReplaceTheNewOne() throws Exception {
        Desktop desktop = new Desktop(1);
        ProjectFile file = desktop.tree.get(0);
        Instant before = Instant.now();
        Thread.sleep(5);
        change(desktop, file, "the newest version");
        desktop.worker.syncFileBackups();
        service.cleanDeleted();

        arrivesLate(desktop, file.getId().toString(), file.getUid(), file.getName(), "an old version", before);

        assertEquals(Map.of("exhibit-1.pdf", "the newest version"), desktop.onPhone());
        assertEquals(1, desktop.rows().size());
        assertTrue(bytesExist(desktop.rows().get(0)));
        assertEquals((long) file.getFileSize(), quota.usedBytes(desktop.userId));
    }

    @Test void anOldCopyArrivingLateDoesNotHideTheFileNowInItsPlace() throws Exception {
        Desktop desktop = new Desktop(1);
        ProjectFile replaced = desktop.tree.remove(0);
        Instant before = Instant.now();
        Thread.sleep(5);
        desktop.add(9, UUID.randomUUID().toString(), replaced.getName(), "another file");
        desktop.worker.syncFileBackups();

        arrivesLate(desktop, replaced.getId().toString(), replaced.getUid(), replaced.getName(), "the file before", before);

        assertEquals(Map.of("exhibit-1.pdf", "another file"), desktop.onPhone());
    }

    @Test void aDeletedFileDoesNotComeBackAndALateDeletionDoesNotRemoveANewerCopy() throws Exception {
        Desktop desktop = new Desktop(1);
        ProjectFile file = desktop.tree.get(0);
        String id = file.getId().toString();
        Instant copyRead = Instant.now();
        Thread.sleep(5);
        Instant deleted = Instant.now();
        service.delete(desktop.userId, desktop.device, "42", id, deleted);
        arrivesLate(desktop, id, file.getUid(), file.getName(), "synthetic 1", copyRead);
        assertEquals(Map.of(), desktop.onPhone());

        Thread.sleep(5);
        desktop.worker.syncFileBackups(); // the file is on the disk again
        assertEquals(Map.of("exhibit-1.pdf", "synthetic 1"), desktop.onPhone());
        assertThrows(OlderSourceException.class, () -> service.delete(desktop.userId, desktop.device, "42", id, deleted));
        assertEquals(Map.of("exhibit-1.pdf", "synthetic 1"), desktop.onPhone());
    }

    /** A clock set back by hours must not stop the backup until it has caught up. */
    @Test void aClockSetBackByHoursDoesNotStopTheBackup() throws Exception {
        Desktop desktop = new Desktop(1);
        ProjectFile file = desktop.tree.get(0);
        byte[] bytes = "changed".getBytes(StandardCharsets.UTF_8);
        service.put(desktop.userId, desktop.device, "42", file.getId().toString(), file.getUid(), file.getName(), file.getName(), null,
                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)),
                new ByteArrayInputStream(bytes), bytes.length, Instant.now().minusSeconds(8 * 3600));
        assertEquals(Map.of("exhibit-1.pdf", "changed"), desktop.onPhone());
    }

    /** What the cloud has was sent while the computer's clock was four minutes fast; the clock is right again now. */
    private long sentWithAFastClock(Desktop desktop) {
        long fast = Instant.now().plusSeconds(240).toEpochMilli();
        for (MobileFileBackup row : desktop.rows()) { row.setSourceAt(fast); backups.save(row); }
        var list = manifests.findByUserIdAndDeviceIdAndProjectKey(desktop.userId, desktop.device, "42").orElseThrow();
        list.setSourceAt(fast); manifests.save(list);
        var state = deviceStates.findByUserIdAndDeviceId(desktop.userId, desktop.device).orElseThrow();
        state.setDirectorySourceAt(fast); deviceStates.save(state);
        return fast;
    }

    @Test void whatChangesAfterAFastClockIsCorrectedIsStoredInTheSameRun() throws Exception {
        Desktop desktop = new Desktop(2);
        ProjectFile first = desktop.tree.get(0);
        long fast = sentWithAFastClock(desktop);
        // The cloud does not pretend to have stored it: this is what the desktop goes by
        byte[] bytes = "refused".getBytes(StandardCharsets.UTF_8);
        String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        assertEquals(fast, assertThrows(OlderSourceException.class, () -> service.put(desktop.userId, desktop.device, "42",
                first.getId().toString(), first.getUid(), first.getName(), first.getName(), null, sha,
                new ByteArrayInputStream(bytes), bytes.length, Instant.now())).getNewestSourceAt());

        change(desktop, first, "changed after the clock was corrected");
        change(desktop, desktop.tree.get(1), "this one too");
        first.setAiBlocked(true);
        desktop.project.setName("Renamed after the clock was corrected");
        PUTS.set(0);
        desktop.worker.syncFileBackups();
        service.cleanDeleted();

        assertEquals(Map.of("exhibit-1.pdf", "changed after the clock was corrected", "exhibit-2.pdf", "this one too"), desktop.onPhone());
        assertEquals(2, PUTS.get(), "once refused, the desktop knows the time to go on from");
        assertEquals(Set.of(first.getUid()), service.aiBlockedUids(desktop.userId, desktop.device, "42"));
        assertEquals("Renamed after the clock was corrected",
                directories.findByUserIdAndDeviceId(desktop.userId, desktop.device).get(0).getName());
        // and the next change, still within those four minutes
        change(desktop, first, "changed once more");
        desktop.worker.syncFileBackups();
        assertEquals("changed once more", desktop.onPhone().get("exhibit-1.pdf"));
    }

    @Test void aFileDeletedAfterAFastClockIsCorrectedLeavesTheCloud() throws Exception {
        Desktop desktop = new Desktop(2);
        ProjectFile gone = desktop.tree.remove(0);
        sentWithAFastClock(desktop);
        HandDeletedFile record = new HandDeletedFile();
        record.setProjectId(42L); record.setFileUid(gone.getUid());
        var records = mock(HandDeletedFileRepository.class);
        when(records.findAll()).thenReturn(List.of(record));
        ReflectionTestUtils.setField(desktop.worker, "handDeletedFiles", records);

        desktop.worker.syncFileBackups();

        assertEquals(Set.of("exhibit-2.pdf"), desktop.onPhone().keySet());
        assertTrue(desktop.rows().stream().anyMatch(row -> gone.getUid().equals(row.getUid()) && row.isHeld()));
        verify(records).deleteAll(List.of(record));
    }
}
