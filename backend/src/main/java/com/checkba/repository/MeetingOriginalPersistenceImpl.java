// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.repository;

import com.checkba.model.entity.MeetingRecording;
import com.checkba.model.entity.MeetingTranscriptAttempt;
import com.checkba.model.entity.MeetingTranscriptOriginal;
import com.checkba.model.entity.Project;
import jakarta.persistence.*;
import org.springframework.transaction.annotation.Transactional;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Objects;

/** Shares ProjectService's project-first lock order. Every write and deletion is one transaction. */
@Transactional
public class MeetingOriginalPersistenceImpl implements MeetingOriginalPersistence {
    @PersistenceContext private EntityManager em;

    private MeetingRecording locked(Long id) {
        List<Long> projects = em.createQuery("select m.projectId from MeetingRecording m where m.id=:id", Long.class)
                .setParameter("id", id).setFlushMode(FlushModeType.COMMIT).getResultList();
        if (projects.isEmpty()) return null;
        var owners = em.createQuery("select p from Project p where p.id=:id", Project.class)
                .setParameter("id", projects.get(0)).setLockMode(LockModeType.PESSIMISTIC_WRITE).setFlushMode(FlushModeType.COMMIT).getResultList();
        if (owners.isEmpty()) return null;
        var rows = em.createQuery("select m from MeetingRecording m where m.id=:id", MeetingRecording.class)
                .setParameter("id", id).setLockMode(LockModeType.PESSIMISTIC_WRITE).setFlushMode(FlushModeType.COMMIT).getResultList();
        if (rows.isEmpty()) return null;
        em.refresh(rows.get(0)); // do not trust an OpenEntityManagerInView cached entity
        return rows.get(0);
    }

    @Override public MeetingRecording saveExisting(MeetingRecording incoming) {
        MeetingRecording detached = new MeetingRecording();
        org.springframework.beans.BeanUtils.copyProperties(incoming, detached);
        MeetingRecording current = locked(incoming.getId());
        // Late completion/failure/poll after deletion must never recreate a recording.
        if (current == null) return incoming;
        if (current.getRowVersion() != detached.getRowVersion()) return current;
        // Status/error callbacks must not publish text left in memory after a rolled-back result.
        detached.setTranscriptJson(current.getTranscriptJson());
        detached.setSummaryJson(current.getSummaryJson());
        detached.setTranscriptAttemptId(current.getTranscriptAttemptId());
        MeetingRecording saved = em.merge(detached);
        em.flush();
        // Several polling paths retain their input between writes. Keep its version current too.
        org.springframework.beans.BeanUtils.copyProperties(saved, incoming);
        return saved;
    }

    @Override public MeetingRecording beginAttempt(MeetingRecording meeting, MeetingTranscriptAttempt attempt) {
        meeting.setAttemptId(attempt.getAttemptId());
        MeetingRecording saved = saveExisting(meeting);
        MeetingRecording current = locked(meeting.getId()); // null when the recording was deleted meanwhile
        if (current != null && Objects.equals(current.getAttemptId(), attempt.getAttemptId())) em.persist(attempt);
        return saved;
    }

    @Override public void failAttempt(Long meetingId, String attemptId, String error) {
        MeetingRecording current = locked(meetingId);
        if (current == null || !Objects.equals(current.getAttemptId(), attemptId)
                || !MeetingRecording.STATUS_TRANSCRIBING.equals(current.getStatus())) return;
        current.setStatus(MeetingRecording.STATUS_FAILED); current.setError(error);
    }

    @Override public MeetingRecording updateAutoInterview(MeetingRecording expected, String nextState) {
        String state = expected.getAutoInterview();
        String attempt = attemptKey(expected);
        MeetingRecording current = locked(expected.getId());
        if (current == null || !Objects.equals(current.getAutoInterview(), state)
                || !Objects.equals(attemptKey(current), attempt)) return null;
        // Update only this workflow's field on the locked current version, never merge its old text.
        current.setAutoInterview(nextState);
        em.flush();
        return current;
    }

    /** Rows submitted before attempts existed keep the key their originals were stored under. */
    private String attemptKey(MeetingRecording m) {
        if (m.getAttemptId() != null) return "attempt:" + m.getAttemptId();
        if (m.getGatewayTaskId() != null) return "gateway:" + m.getGatewayTaskId();
        if (m.getTingwuTaskId() != null) return "tingwu:" + m.getTingwuTaskId();
        return "local:" + (m.getTranscribingStartedAt() == null ? "unrecorded"
                : m.getTranscribingStartedAt().truncatedTo(ChronoUnit.MILLIS));
    }

    @Override public MeetingRecording recordSubmittedTask(MeetingRecording expected, String taskId, boolean platform) {
        String attempt = attemptKey(expected);
        MeetingRecording current = locked(expected.getId());
        if (current == null || !MeetingRecording.STATUS_TRANSCRIBING.equals(current.getStatus())
                || !Objects.equals(attemptKey(current), attempt)) return null;
        // One attempt has one upstream task. The attempt key no longer changes when the first ID arrives.
        String known = platform ? current.getGatewayTaskId() : current.getTingwuTaskId();
        if (known != null && !known.equals(taskId)) return null;
        // A concurrent rename must not lose the upstream task ID (and its existing charge).
        if (platform) current.setGatewayTaskId(taskId); else current.setTingwuTaskId(taskId);
        current.setLastPolledAt(java.time.LocalDateTime.now());
        em.flush();
        return current;
    }

    @Override public MeetingRecording publishTranscript(MeetingRecording attempt, String transcript, String summary, boolean empty) {
        String requestedAttempt = attemptKey(attempt);
        MeetingRecording current = locked(attempt.getId());
        if (current == null) return attempt;
        if (!Objects.equals(attemptKey(current), requestedAttempt)) return current;
        String key = attemptKey(current);
        var existing = em.createQuery("select o from MeetingTranscriptOriginal o where o.meetingId=:id and o.attemptKey=:key", MeetingTranscriptOriginal.class)
                .setParameter("id", current.getId()).setParameter("key", key).getResultList();
        if (!existing.isEmpty()) return current; // duplicate delivery cannot rewrite the original or projection
        preserve(current);
        em.persist(MeetingTranscriptOriginal.capture(current, key, transcript, false));
        em.flush(); // original must be stored successfully before publishing the projection
        current.setTranscriptJson(transcript); current.setSummaryJson(summary);
        current.setTranscriptAttemptId(current.getAttemptId());
        current.setStatus(empty ? MeetingRecording.STATUS_EMPTY : MeetingRecording.STATUS_TRANSCRIBED);
        current.setError(null);
        em.flush(); // failure rolls back both snapshot and projection
        return current;
    }

    /**
     * Whatever is on screen must have an original before it can be replaced. Text written while an older version was
     * running (after a rollback) is not among the originals, so having some originals is not enough.
     */
    private void preserve(MeetingRecording m) {
        String text = m.getTranscriptJson();
        if (text == null) return;
        var originals = readOriginals(m.getId());
        if (originals.stream().anyMatch(o -> text.equals(o.getTranscriptJson()))) return;
        long legacy = originals.stream().filter(o -> o.getAttemptKey().startsWith("legacy")).count();
        em.persist(MeetingTranscriptOriginal.capture(m, legacy == 0 ? "legacy" : "legacy:" + (legacy + 1), text, true));
    }

    @Override public void preserveLegacy(Long id) {
        MeetingRecording m = locked(id);
        if (m != null) preserve(m);
    }

    @Override public void deleteWithOriginals(Long id) {
        MeetingRecording m = locked(id);
        if (m == null) return;
        em.createQuery("delete from MeetingTranscriptOriginal o where o.meetingId=:id").setParameter("id", id).executeUpdate();
        em.createQuery("delete from MeetingTranscriptAttempt a where a.meetingId=:id").setParameter("id", id).executeUpdate();
        em.remove(m);
    }

    @Override @Transactional(readOnly = true)
    public List<MeetingTranscriptOriginal> readOriginals(Long id) {
        return em.createQuery("select o from MeetingTranscriptOriginal o where o.meetingId=:id order by o.id", MeetingTranscriptOriginal.class)
                .setParameter("id", id).getResultList();
    }
}
