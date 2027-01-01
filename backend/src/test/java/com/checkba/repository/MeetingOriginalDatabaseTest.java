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
import java.time.temporal.ChronoUnit;
import static org.junit.jupiter.api.Assertions.*;

@DataJpaTest(properties = {"spring.jpa.hibernate.ddl-auto=update", "spring.jpa.show-sql=false"})
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
abstract class MeetingOriginalDatabaseTest {
    @Autowired ProjectTranscriptVocabularyRepository vocabularies;
    @Autowired ProjectTranscriptConsentRepository consents;

    @Test void vocabularyAndDefaultOffConsentRoundTripAndRollbackOnBothDatabases() {
        var words = new ProjectTranscriptVocabulary(); words.setProjectId(987654L);
        words.setTermsJson("[{\"text\":\"林青\",\"source\":\"MANUAL\"}]");
        var stored = vocabularies.saveAndFlush(words);
        assertEquals(words.getTermsJson(), vocabularies.findByProjectId(987654L).orElseThrow().getTermsJson());
        var consent = new ProjectTranscriptConsent(); consent.setProjectId(987654L);
        consents.saveAndFlush(consent);
        assertFalse(consents.findByProjectId(987654L).orElseThrow().isEnabled());
        assertThrows(IllegalStateException.class, () -> new TransactionTemplate(transactions).executeWithoutResult(tx -> {
            var pending = vocabularies.findById(stored.getId()).orElseThrow();
            pending.setTermsJson("[]"); vocabularies.saveAndFlush(pending);
            throw new IllegalStateException("synthetic rollback");
        }));
        assertEquals(words.getTermsJson(), vocabularies.findById(stored.getId()).orElseThrow().getTermsJson());
        assertThrows(org.springframework.dao.DataIntegrityViolationException.class, () -> {
            var duplicate = new ProjectTranscriptVocabulary(); duplicate.setProjectId(987654L);
            vocabularies.saveAndFlush(duplicate);
        });
        vocabularies.deleteById(stored.getId()); consents.deleteById(consent.getId());
    }
    @Autowired MeetingRecordingRepository meetings;
    @Autowired MeetingTranscriptAttemptRepository attempts;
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

    /** A recording without attempt or task ID is keyed by its start time; both databases round that to microseconds. */
    @Test void startTimeRoundedByTheDatabaseIsStillTheSameTranscription() {
        for (int nanos : new int[]{123_999_600, 123_999_500, 123_999_499, 999_999_600}) {
            var m = recording(null);
            var started = LocalDateTime.of(2026, 12, 31, 23, 59, 59, nanos);
            m.setTranscribingStartedAt(started);
            m = meetings.saveAndFlush(m);
            assertEquals(started, m.getTranscribingStartedAt(), "the saved instance keeps its nanoseconds");
            var stored = meetings.findById(m.getId()).orElseThrow().getTranscribingStartedAt();
            assertEquals(started.plusNanos(500).truncatedTo(ChronoUnit.MICROS), stored);

            assertNotNull(meetings.updateAutoInterview(m, MeetingRecording.AUTO_PENDING), "workflow update lost at " + nanos);
            assertEquals("text", meetings.publishTranscript(m, "text", null, false).getTranscriptJson(), "transcript lost at " + nanos);
            // Keys already in the database were computed from the stored time: same key, so a repeated result adds nothing.
            meetings.publishTranscript(meetings.findById(m.getId()).orElseThrow(), "again", null, false);
            var originals = meetings.readOriginals(m.getId());
            assertEquals(1, originals.size());
            assertEquals("local:" + stored.truncatedTo(ChronoUnit.MILLIS), originals.get(0).getAttemptKey());

            var submitted = recording(null);
            submitted.setTranscribingStartedAt(started);
            submitted = meetings.saveAndFlush(submitted);
            assertNotNull(meetings.recordSubmittedTask(submitted, "task-" + nanos, true), "task number lost at " + nanos);
        }
    }

    @Test void legacyMigrationIsIdempotentAndDoesNotInventMetadata() {
        var legacy = meetings.findByProjectIdOrderByCreatedAtDesc(1L).stream()
                .filter(m -> "Legacy fixture".equals(m.getTitle())).findFirst().orElseThrow();
        String before = legacy.getTranscriptJson();
        var created = legacy.getCreatedAt(); var updated = legacy.getUpdatedAt();
        long version = legacy.getRowVersion();
        meetings.preserveLegacy(legacy.getId()); meetings.preserveLegacy(legacy.getId());
        var originals = meetings.readOriginals(legacy.getId());
        assertEquals(1, originals.size()); var o = originals.get(0);
        assertEquals("historical_standardized", o.getOrigin()); assertEquals(before, o.getTranscriptJson());
        assertNull(o.getProvider()); assertNull(o.getRequestedModel()); assertNull(o.getAudioHash()); assertNull(o.getGeneratedAt());
        assertNotNull(o.getPreservedAt());
        var after = meetings.findById(legacy.getId()).orElseThrow();
        assertEquals(created, after.getCreatedAt()); assertEquals(updated, after.getUpdatedAt());
        assertEquals(version, after.getRowVersion());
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

    @Test void malformedHistoricalTextIsKeptAndDistinguishedFromEmptySuccess() {
        for (String text : new String[]{"[broken", "", "{}", "[] trailing", "[]"}) {
            var m = recording(text);
            m.setStatus(MeetingRecording.STATUS_TRANSCRIBED);
            m.setGatewayTaskId("old-gateway"); m.setTingwuTaskId("old-tingwu");
            meetings.saveExisting(m);
            meetings.preserveLegacy(m.getId()); meetings.preserveLegacy(m.getId());
            var originals = meetings.readOriginals(m.getId());
            assertEquals(1, originals.size()); var original = originals.get(0);
            assertEquals(text, original.getTranscriptJson());
            assertEquals(text.equals("[]") ? "EMPTY" : "NEEDS_REVIEW", original.getContentState());
            assertEquals("old-gateway", original.getGatewayTaskId());
            assertEquals("old-tingwu", original.getTingwuTaskId());
            assertNull(original.getProvider());
            assertEquals(text, meetings.findById(m.getId()).orElseThrow().getTranscriptJson());
        }
        var silent = recording(null);
        meetings.publishTranscript(silent, "[]", null, true);
        assertEquals("EMPTY", meetings.readOriginals(silent.getId()).get(0).getContentState());
        assertEquals(MeetingRecording.STATUS_EMPTY, meetings.findById(silent.getId()).orElseThrow().getStatus());
    }

    @Test void staleWholeRowAndFailureCannotOverwritePublishedTextOrStatus() {
        var m = recording(null);
        var stale = meetings.findById(m.getId()).orElseThrow();
        meetings.publishTranscript(m, "new", null, false);
        stale.setStatus(MeetingRecording.STATUS_FAILED); stale.setError("late failure");
        meetings.saveExisting(stale);
        assertThrows(org.springframework.orm.ObjectOptimisticLockingFailureException.class, () -> meetings.saveAndFlush(stale));
        var current = meetings.findById(m.getId()).orElseThrow();
        assertEquals("new", current.getTranscriptJson());
        assertEquals(MeetingRecording.STATUS_TRANSCRIBED, current.getStatus());
        assertTrue(current.getRowVersion() > stale.getRowVersion());
    }

    @Test void automaticInterviewCompletionCannotRestoreOldTranscriptOrVersion() throws Exception {
        var m = recording("old");
        m = meetings.updateAutoInterview(m, MeetingRecording.AUTO_PENDING);
        m = meetings.updateAutoInterview(m, MeetingRecording.AUTO_GENERATING);
        final Long id = m.getId();
        var read = new java.util.concurrent.CountDownLatch(1);
        var resume = new java.util.concurrent.CountDownLatch(1);
        var pool = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            var completion = pool.submit(() -> {
                var old = meetings.findById(id).orElseThrow();
                read.countDown();
                if (!resume.await(10, java.util.concurrent.TimeUnit.SECONDS)) throw new AssertionError("resume timeout");
                return meetings.updateAutoInterview(old, MeetingRecording.AUTO_DONE);
            });
            assertTrue(read.await(10, java.util.concurrent.TimeUnit.SECONDS));
            var published = meetings.publishTranscript(m, "new", null, false);
            long revision = published.getRowVersion();
            resume.countDown();
            assertNotNull(completion.get(10, java.util.concurrent.TimeUnit.SECONDS));
            var current = meetings.findById(id).orElseThrow();
            assertEquals("new", current.getTranscriptJson());
            assertEquals(MeetingRecording.AUTO_DONE, current.getAutoInterview());
            assertTrue(current.getRowVersion() > revision);
            assertEquals(2, meetings.readOriginals(id).size());
        } finally { resume.countDown(); pool.shutdownNow(); }
    }

    @Test void automaticInterviewCannotCompleteAnotherAttemptOrRecreateDeletedRecording() {
        var old = meetings.updateAutoInterview(recording(null), MeetingRecording.AUTO_GENERATING);
        var retry = meetings.findById(old.getId()).orElseThrow();
        retry.setGatewayTaskId("new-attempt"); meetings.saveExisting(retry);
        assertNull(meetings.updateAutoInterview(old, MeetingRecording.AUTO_DONE));
        meetings.deleteWithOriginals(old.getId());
        assertNull(meetings.updateAutoInterview(retry, MeetingRecording.AUTO_FAILED));
        assertFalse(meetings.existsById(old.getId()));
    }

    @Test void taskIdSurvivesConcurrentMetadataChangeButNeverAttachesToAnotherAttempt() {
        var submitted = recording(null);
        var renamed = meetings.findById(submitted.getId()).orElseThrow();
        renamed.setTitle("New title"); meetings.saveExisting(renamed);
        var saved = meetings.recordSubmittedTask(submitted, "paid-task", true);
        assertNotNull(saved); assertEquals("New title", saved.getTitle());
        assertEquals("paid-task", meetings.findById(submitted.getId()).orElseThrow().getGatewayTaskId());
        assertNull(meetings.recordSubmittedTask(submitted, "late-task", true));
        meetings.deleteWithOriginals(saved.getId());
        assertNull(meetings.recordSubmittedTask(saved, "deleted-task", true));
    }

    private static final String WORDS = "[{\"text\":\"林青\",\"source\":\"MANUAL\"}]";

    MeetingRecording begin(MeetingRecording meeting) {
        meeting.setStatus(MeetingRecording.STATUS_TRANSCRIBING); meeting.setError(null);
        meeting.setGatewayTaskId(null); meeting.setTingwuTaskId(null);
        return meetings.beginAttempt(meeting, MeetingTranscriptAttempt.start(meeting, "PLATFORM",
                MeetingTranscriptAttempt.REASON_SENDING_UNAVAILABLE));
    }

    @Test void eachResubmissionStoresItsOwnAttemptAndLateResultsCannotReachTheNextOne() {
        var first = begin(recording("[{\"text\":\"old\"}]"));
        assertEquals(1, attempts.findByMeetingIdOrderById(first.getId()).size());
        var row = attempts.findByAttemptId(first.getAttemptId()).orElseThrow();
        assertEquals("[]", row.getTermsJson()); assertEquals(MeetingTranscriptAttempt.NOT_SENT, row.getDelivery());
        assertEquals("SENDING_UNAVAILABLE", row.getUnusedReason()); assertNull(row.getSentAt()); assertNull(row.getSubmittingAt());

        meetings.failAttempt(first.getId(), first.getAttemptId(), "synthetic failure");
        assertEquals(MeetingRecording.STATUS_FAILED, meetings.findById(first.getId()).orElseThrow().getStatus());
        var second = begin(meetings.findById(first.getId()).orElseThrow());
        assertNotEquals(first.getAttemptId(), second.getAttemptId());

        meetings.failAttempt(first.getId(), first.getAttemptId(), "late failure");
        assertNull(meetings.recordSubmittedTask(first, "late-task", true));
        meetings.publishTranscript(first, "[{\"text\":\"late\"}]", null, false);
        var current = meetings.findById(first.getId()).orElseThrow();
        assertEquals(MeetingRecording.STATUS_TRANSCRIBING, current.getStatus());
        assertNull(current.getError()); assertNull(current.getGatewayTaskId());
        assertNull(current.getTranscriptAttemptId());
        assertEquals("[{\"text\":\"old\"}]", current.getTranscriptJson());

        assertNotNull(meetings.recordSubmittedTask(second, "second-task", true));
        assertNull(meetings.recordSubmittedTask(second, "duplicate-task", true));
        meetings.publishTranscript(second, "[{\"text\":\"new\"}]", null, false);
        var done = meetings.findById(first.getId()).orElseThrow();
        assertEquals("second-task", done.getGatewayTaskId());
        assertEquals(second.getAttemptId(), done.getTranscriptAttemptId());
        assertEquals("attempt:" + second.getAttemptId(), meetings.readOriginals(first.getId()).get(1).getAttemptKey());
        meetings.failAttempt(first.getId(), second.getAttemptId(), "failure after the result");
        assertEquals(MeetingRecording.STATUS_TRANSCRIBED, meetings.findById(first.getId()).orElseThrow().getStatus());
    }

    /** An older version submits again without knowing attempts: new task, old attemptId. */
    private MeetingRecording submittedByOlderVersion(Long id, String column, String task) {
        new TransactionTemplate(transactions).executeWithoutResult(tx -> em.createQuery("update MeetingRecording r set"
                        + " r.gatewayTaskId=null, r.tingwuTaskId=null, r.status='TRANSCRIBING' where r.id=:id")
                .setParameter("id", id).executeUpdate());
        new TransactionTemplate(transactions).executeWithoutResult(tx ->
                em.createQuery("update MeetingRecording r set r." + column + "=:task where r.id=:id")
                        .setParameter("task", task).setParameter("id", id).executeUpdate());
        return meetings.findById(id).orElseThrow();
    }

    @Test void resultOfATaskSubmittedAfterARollbackIsKeptOnceAndNotClaimedForTheOldAttempt() {
        for (String column : java.util.List.of("gatewayTaskId", "tingwuTaskId")) {
            var first = begin(recording(null));
            meetings.recordSubmittedTask(first, "same-number", true);
            meetings.publishTranscript(first, "[]", null, true);
            var paid = submittedByOlderVersion(first.getId(), column, column.equals("gatewayTaskId") ? "paid" : "same-number");
            var done = meetings.publishTranscript(paid, "[{\"text\":\"paid\"}]", "summary", false);
            assertEquals(MeetingRecording.STATUS_TRANSCRIBED, done.getStatus());
            meetings.publishTranscript(paid, "[{\"text\":\"again\"}]", null, false);
            var current = meetings.findById(first.getId()).orElseThrow();
            assertEquals("[{\"text\":\"paid\"}]", current.getTranscriptJson());
            assertNull(current.getTranscriptAttemptId());
            var originals = meetings.readOriginals(first.getId());
            assertEquals(2, originals.size());
            assertEquals(column.equals("gatewayTaskId") ? "gateway:paid" : "tingwu:same-number", originals.get(1).getAttemptKey());
            assertEquals(column.equals("gatewayTaskId") ? "PLATFORM" : "BYOK", originals.get(1).getProvider());
            // The next real submission is attributed as usual.
            var next = begin(current);
            meetings.publishTranscript(next, "[{\"text\":\"next\"}]", null, false);
            assertEquals(next.getAttemptId(), meetings.findById(first.getId()).orElseThrow().getTranscriptAttemptId());
        }
    }

    @Test void oldTextNeverTakesTheTaskNumberOfTheSubmissionThatReplacesIt() {
        var m = begin(recording("[{\"text\":\"old\"}]"));
        meetings.recordSubmittedTask(m, "new-task", true);
        meetings.preserveLegacy(m.getId()); // opened while the new task is running
        var other = begin(recording("[{\"text\":\"old\"}]"));
        other = meetings.recordSubmittedTask(other, "new-task-2", true);
        meetings.publishTranscript(other, "[{\"text\":\"new\"}]", null, false);
        for (Long id : java.util.List.of(m.getId(), other.getId())) {
            var legacy = meetings.readOriginals(id).get(0);
            assertEquals("legacy", legacy.getAttemptKey());
            assertNull(legacy.getGatewayTaskId()); assertNull(legacy.getTingwuTaskId());
        }
        assertEquals("new-task-2", meetings.readOriginals(other.getId()).get(1).getGatewayTaskId());
        // Submitted by the version before attempts: the row's task is not the old text's either.
        var before = recording("[]"); before.setGatewayTaskId("running"); meetings.saveExisting(before);
        meetings.preserveLegacy(before.getId());
        assertNull(meetings.readOriginals(before.getId()).get(0).getGatewayTaskId());
    }

    @Test void submissionIsMarkedOnceAndOnlyForTheCurrentAttempt() {
        var first = begin(recording(null));
        assertFalse(meetings.mayHaveSubmitted(first.getAttemptId()));
        assertFalse(meetings.enterSubmission(first.getId(), "another"));
        assertFalse(meetings.enterSubmission(first.getId(), null));
        assertTrue(meetings.enterSubmission(first.getId(), first.getAttemptId()));
        assertTrue(meetings.mayHaveSubmitted(first.getAttemptId()));
        assertFalse(meetings.enterSubmission(first.getId(), first.getAttemptId()));
        assertTrue(meetings.mayHaveSubmitted("unknown"));

        meetings.failAttempt(first.getId(), first.getAttemptId(), "synthetic failure");
        var second = begin(meetings.findById(first.getId()).orElseThrow());
        assertFalse(meetings.enterSubmission(first.getId(), first.getAttemptId()));
        assertFalse(meetings.mayHaveSubmitted(second.getAttemptId()));
        assertNotNull(meetings.recordSubmittedTask(second, "platform-task", true));
        assertNull(meetings.recordSubmittedTask(second, "other-channel", false));
        meetings.deleteWithOriginals(second.getId());
        assertFalse(meetings.enterSubmission(second.getId(), second.getAttemptId()));
    }

    @Test void textWrittenByAnOlderVersionIsPreservedBeforeItIsReplaced() {
        var m = begin(recording(null));
        meetings.publishTranscript(m, "[[]]", null, true);
        for (String written : java.util.List.of("[{\"text\":\"after rollback\"}]", "[{\"text\":\"after another rollback\"}]")) {
            new TransactionTemplate(transactions).executeWithoutResult(tx -> // an older version knows nothing about originals
                    em.createQuery("update MeetingRecording r set r.transcriptJson=:text where r.id=:id")
                            .setParameter("text", written).setParameter("id", m.getId()).executeUpdate());
            meetings.preserveLegacy(m.getId()); meetings.preserveLegacy(m.getId());
            assertNull(meetings.findById(m.getId()).orElseThrow().getTranscriptAttemptId());
        }
        meetings.publishTranscript(begin(meetings.findById(m.getId()).orElseThrow()), "[{\"text\":\"new\"}]", null, false);
        assertEquals(java.util.List.of("[[]]", "[{\"text\":\"after rollback\"}]", "[{\"text\":\"after another rollback\"}]", "[{\"text\":\"new\"}]"),
                meetings.readOriginals(m.getId()).stream().map(MeetingTranscriptOriginal::getTranscriptJson).toList());
    }

    @Test void restartingKeepsTheSourceOfTheTextStillOnScreen() {
        var first = begin(recording(null));
        meetings.publishTranscript(first, "[{\"text\":\"first\"}]", null, false);
        var again = meetings.findById(first.getId()).orElseThrow();
        again.setTranscriptAttemptId(null); // a caller cannot detach or relabel the published text
        var second = begin(again);
        var current = meetings.findById(first.getId()).orElseThrow();
        assertEquals(second.getAttemptId(), current.getAttemptId());
        assertEquals(first.getAttemptId(), current.getTranscriptAttemptId());
        assertEquals("[{\"text\":\"first\"}]", current.getTranscriptJson());
    }

    @Test void losingOrDeletedSubmissionLeavesNoAttempt() {
        var stale = recording(null);
        var renamed = meetings.findById(stale.getId()).orElseThrow();
        renamed.setTitle("Renamed"); meetings.saveExisting(renamed);
        var result = begin(stale);
        assertNull(result.getAttemptId());
        assertTrue(attempts.findByMeetingIdOrderById(stale.getId()).isEmpty());

        var deleted = begin(recording(null));
        meetings.deleteWithOriginals(deleted.getId());
        assertTrue(attempts.findByMeetingIdOrderById(deleted.getId()).isEmpty());
        String lost = deleted.getAttemptId();
        assertEquals(lost, begin(deleted).getAttemptId());
        assertFalse(meetings.existsById(deleted.getId()));
        assertTrue(attempts.findByMeetingIdOrderById(deleted.getId()).isEmpty());

        var rolledBack = recording(null);
        assertThrows(IllegalStateException.class, () -> new TransactionTemplate(transactions).executeWithoutResult(tx -> {
            begin(rolledBack); throw new IllegalStateException("synthetic failure");
        }));
        assertTrue(attempts.findByMeetingIdOrderById(rolledBack.getId()).isEmpty());
        assertNull(meetings.findById(rolledBack.getId()).orElseThrow().getAttemptId());
    }

    @Test void namesCountAsSentOnlyInOrderAndOnlyForTheCurrentAttempt() {
        var first = begin(recording(null)); String id = first.getAttemptId();
        assertEquals(0, attempts.markSending(id, java.time.Instant.now())); // nothing frozen
        assertEquals(1, attempts.freezeTerms(id, WORDS, "notice-1", "rules-1"));
        assertEquals(0, attempts.freezeTerms(id, "[{\"text\":\"other\"}]", "notice-1", "rules-1"));
        assertEquals(0, attempts.markAccepted(id)); // no receipt without a send
        assertEquals(MeetingTranscriptAttempt.NOT_SENT, attempts.findByAttemptId(id).orElseThrow().getDelivery());
        assertEquals(1, attempts.markUnused(id, "SYNTHETIC"));
        assertEquals(1, attempts.markSending(id, java.time.Instant.now()));
        var sending = attempts.findByAttemptId(id).orElseThrow();
        assertEquals(MeetingTranscriptAttempt.UNCONFIRMED, sending.getDelivery());
        assertEquals(WORDS, sending.getTermsJson()); assertNull(sending.getUnusedReason());
        assertEquals(0, attempts.markUnused(id, "LATE")); // sent names cannot be written off as unused

        meetings.failAttempt(first.getId(), id, "synthetic failure");
        assertEquals(0, attempts.markAccepted(id));
        var second = begin(meetings.findById(first.getId()).orElseThrow());
        assertEquals(0, attempts.markAccepted(id)); // late receipt of the replaced attempt
        assertEquals(1, attempts.freezeTerms(second.getAttemptId(), WORDS, "notice-1", "rules-1"));
        assertEquals(1, attempts.markSending(second.getAttemptId(), java.time.Instant.now()));
        assertEquals(1, attempts.markAccepted(second.getAttemptId()));
        assertEquals(MeetingTranscriptAttempt.UNCONFIRMED, attempts.findByAttemptId(id).orElseThrow().getDelivery());
        assertEquals(MeetingTranscriptAttempt.ACCEPTED, attempts.findByAttemptId(second.getAttemptId()).orElseThrow().getDelivery());
    }
}
