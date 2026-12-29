// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.repository;

import com.checkba.model.entity.*;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import java.time.LocalDateTime;
import static org.junit.jupiter.api.Assertions.*;

@DataJpaTest(properties = {"spring.jpa.hibernate.ddl-auto=update", "spring.jpa.show-sql=false"})
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
abstract class MeetingOriginalDatabaseTest {
    @Autowired MeetingRecordingRepository meetings;
    @Autowired ProjectRepository projects;
    @Autowired EntityManager em;
    @Autowired PlatformTransactionManager transactions;

    MeetingRecording recording(String text) {
        var p = new Project(); p.setName("Synthetic"); p.setProjectType("LITIGATION");
        p.setListedCompanyName("Synthetic A"); p.setTargetCompanyName("Synthetic B"); p.setUserId(1L);
        p = projects.saveAndFlush(p);
        var m = new MeetingRecording(); m.setProjectId(p.getId()); m.setCreatedBy(1L); m.setTitle("Synthetic recording");
        m.setStatus("TRANSCRIBING"); m.setTranscribingStartedAt(LocalDateTime.now()); m.setTranscriptJson(text);
        return meetings.saveAndFlush(m);
    }

    @Test void legacyMigrationIsIdempotentAndDoesNotInventMetadata() {
        var legacy = meetings.findByProjectIdOrderByCreatedAtDesc(1L).stream()
                .filter(m -> "Legacy fixture".equals(m.getTitle())).findFirst().orElseThrow();
        String before = legacy.getTranscriptJson();
        meetings.preserveLegacy(legacy.getId()); meetings.preserveLegacy(legacy.getId());
        var originals = meetings.readOriginals(legacy.getId());
        assertEquals(1, originals.size()); var o = originals.get(0);
        assertEquals("LEGACY_STANDARDIZED", o.getOrigin()); assertEquals(before, o.getTranscriptJson());
        assertNull(o.getProvider()); assertNull(o.getRequestedModel()); assertNull(o.getAudioHash()); assertNull(o.getGeneratedAt());
        assertNotNull(o.getPreservedAt());
        assertEquals(before, meetings.findById(legacy.getId()).orElseThrow().getTranscriptJson());
    }

    @Test void publishRetainsOldTextAndIsIdempotentAcrossRepeatedResults() {
        var m = recording("[{\"text\":\"old\"}]");
        meetings.publishTranscript(m, "[{\"text\":\"new\"}]", null, false);
        meetings.publishTranscript(m, "[{\"text\":\"changed delivery\"}]", null, false);
        var originals = meetings.readOriginals(m.getId());
        assertEquals(2, originals.size()); assertTrue(originals.get(0).getTranscriptJson().contains("old"));
        assertTrue(originals.get(1).getTranscriptJson().contains("new"));
        assertEquals("[{\"text\":\"new\"}]", meetings.findById(m.getId()).orElseThrow().getTranscriptJson());
    }

    @Test void failureBetweenOriginalAndProjectionRollsBackBothAndCanRetry() {
        var m = recording("old");
        // Managed-entity callback failure after persist/flush is equivalent to the next SQL failing.
        assertThrows(RuntimeException.class, () -> new TransactionTemplate(transactions).execute(status -> {
            meetings.publishTranscript(m, "new", null, false);
            throw new IllegalStateException("synthetic transaction failure");
        }));
        assertTrue(meetings.readOriginals(m.getId()).isEmpty());
        assertEquals("old", meetings.findById(m.getId()).orElseThrow().getTranscriptJson());
        m.setTranscriptJson("not committed"); m.setStatus("FAILED");
        meetings.saveExisting(m);
        assertEquals("old", meetings.findById(m.getId()).orElseThrow().getTranscriptJson());
        meetings.publishTranscript(m, "new", null, false);
        assertEquals(2, meetings.readOriginals(m.getId()).size());
    }

    @Test void migrationFailureKeepsOldRowAndRetryDoesNotDuplicate() {
        var m = recording("old");
        assertThrows(RuntimeException.class, () -> new TransactionTemplate(transactions).execute(status -> {
            meetings.preserveLegacy(m.getId()); throw new IllegalStateException("synthetic failure");
        }));
        assertEquals("old", meetings.findById(m.getId()).orElseThrow().getTranscriptJson());
        assertTrue(meetings.readOriginals(m.getId()).isEmpty());
        meetings.preserveLegacy(m.getId()); meetings.preserveLegacy(m.getId());
        assertEquals(1, meetings.readOriginals(m.getId()).size());
    }

    @Test void deletionBeforeOrAfterResultNeverResurrectsRecording() {
        for (boolean resultFirst : new boolean[]{false, true}) {
            var m = recording(null);
            if (resultFirst) meetings.publishTranscript(m, "[]", null, true);
            meetings.deleteWithOriginals(m.getId());
            meetings.publishTranscript(m, "late", null, false);
            m.setStatus("FAILED"); meetings.saveExisting(m); meetings.preserveLegacy(m.getId());
            assertFalse(meetings.existsById(m.getId())); assertTrue(meetings.readOriginals(m.getId()).isEmpty());
        }
    }

    @Test void deletionFailureRollsBackSnapshotAndRecordingTogether() {
        var m = recording(null); meetings.publishTranscript(m, "[]", null, true);
        assertThrows(RuntimeException.class, () -> new TransactionTemplate(transactions).execute(status -> {
            meetings.deleteWithOriginals(m.getId()); throw new IllegalStateException("synthetic failure");
        }));
        assertTrue(meetings.existsById(m.getId())); assertEquals(1, meetings.readOriginals(m.getId()).size());
    }

    @Test void persistedOriginalIsImmutableEvenIfAManagedInstanceIsChanged() {
        var m = recording(null); meetings.publishTranscript(m, "original", null, false);
        Long id = meetings.readOriginals(m.getId()).get(0).getId();
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            var original = em.find(MeetingTranscriptOriginal.class, id);
            org.springframework.test.util.ReflectionTestUtils.setField(original, "transcriptJson", "replacement");
            em.flush();
        });
        assertEquals("original", meetings.readOriginals(m.getId()).get(0).getTranscriptJson());
    }

    @Test void concurrentDeleteAndPublishSerializeInBothOrders() throws Exception {
        for (boolean resultFirst : new boolean[]{false, true}) {
            var m = recording(null);
            var locked = new java.util.concurrent.CountDownLatch(1);
            var release = new java.util.concurrent.CountDownLatch(1);
            var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
            try {
                var first = pool.submit(() -> new TransactionTemplate(transactions).executeWithoutResult(status -> {
                    em.find(Project.class, m.getProjectId(), jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
                    if (resultFirst) meetings.publishTranscript(m, "original", null, false);
                    else meetings.deleteWithOriginals(m.getId());
                    locked.countDown();
                    try { if (!release.await(10, java.util.concurrent.TimeUnit.SECONDS)) throw new AssertionError("release timeout"); }
                    catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new AssertionError(e); }
                }));
                assertTrue(locked.await(10, java.util.concurrent.TimeUnit.SECONDS));
                var second = pool.submit(() -> {
                    if (resultFirst) meetings.deleteWithOriginals(m.getId());
                    else meetings.publishTranscript(m, "late", null, false);
                });
                release.countDown();
                first.get(10, java.util.concurrent.TimeUnit.SECONDS); second.get(10, java.util.concurrent.TimeUnit.SECONDS);
                assertFalse(meetings.existsById(m.getId())); assertTrue(meetings.readOriginals(m.getId()).isEmpty());
            } finally { release.countDown(); pool.shutdownNow(); }
        }
    }

    @Test void anotherAttemptAndAnotherProjectStayIndependent() {
        var a = recording(null); var b = recording(null);
        meetings.publishTranscript(a, "first", null, false);
        var retry = meetings.findById(a.getId()).orElseThrow();
        retry.setGatewayTaskId("second-task"); retry.setStatus("TRANSCRIBING"); meetings.saveExisting(retry);
        meetings.publishTranscript(a, "stale", null, false);
        meetings.publishTranscript(retry, "second", null, false);
        meetings.publishTranscript(b, "unrelated", null, false);
        meetings.deleteWithOriginals(a.getId());
        assertEquals("unrelated", meetings.findById(b.getId()).orElseThrow().getTranscriptJson());
        assertEquals(1, meetings.readOriginals(b.getId()).size());
    }
}
