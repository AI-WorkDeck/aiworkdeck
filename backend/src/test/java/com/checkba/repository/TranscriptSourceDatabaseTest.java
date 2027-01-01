// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.repository;

import com.checkba.model.entity.*;
import com.checkba.service.ProjectFileAccessService;
import com.checkba.service.ProjectFileService;
import com.checkba.service.ProjectMemberService;
import com.checkba.service.meeting.MeetingRecordingService;
import com.checkba.service.meeting.TranscriptSources;
import com.checkba.storage.StorageService;
import com.checkba.storage.StorageServiceFactory;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** dev-board#484: an export and its sources in a real database, also when two people act at the same moment. */
@DataJpaTest(properties = {"spring.jpa.hibernate.ddl-auto=update", "spring.jpa.show-sql=false"})
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
abstract class TranscriptSourceDatabaseTest {
    static final long LAWYER = 1;
    @Autowired ProjectRepository projects;
    @Autowired ProjectFileRepository files;
    @Autowired UserRepository users;
    @Autowired MeetingRecordingRepository meetings;
    @Autowired MeetingTranscriptAttemptRepository attempts;
    @Autowired PlatformTransactionManager transactions;
    final ProjectMemberService members = mock(ProjectMemberService.class);
    ProjectFileAccessService access, before;
    MeetingRecordingService recordings;
    long project;
    ProjectFile material, audio;
    MeetingRecording meeting;

    @BeforeEach void setup() {
        if (users.findById(LAWYER).isEmpty()) {
            User lawyer = new User(); lawyer.setUsername("synthetic"); lawyer.setDisplayName("合成律师"); lawyer.setPassword("x"); lawyer.setRole("USER");
            assertEquals(LAWYER, users.saveAndFlush(lawyer).getId());
        }
        when(members.hasReadPermission(anyLong(), eq(LAWYER))).thenReturn(true);
        when(members.hasWritePermission(anyLong(), eq(LAWYER))).thenReturn(true);
        access = new ProjectFileAccessService(members, users, files);
        ReflectionTestUtils.setField(access, "transcripts", new TranscriptSources(attempts, meetings, new ObjectMapper()));
        ReflectionTestUtils.setField(access, "projects", projects);
        before = ProjectFileAccessService.decideSources(access);

        ProjectFileService writer = mock(ProjectFileService.class);
        when(writer.ensureFolderPath(anyLong(), anyLong(), any())).thenAnswer(i -> file(i.getArgument(0), "录音"));
        when(writer.createFile(anyLong(), any(), anyString(), anyString(), anyLong(), any(), any(), anyLong(),
                any(ProjectFileService.ConflictPolicy.class))).thenAnswer(i -> file(i.getArgument(0), i.getArgument(2)));
        StorageServiceFactory storage = mock(StorageServiceFactory.class);
        when(storage.getStorageService()).thenReturn(mock(StorageService.class));
        recordings = new MeetingRecordingService(meetings, files, writer, storage);
        ReflectionTestUtils.setField(recordings, "fileAccess", access);

        project = project();
        material = file(project, "名单.docx"); audio = file(project, "会议.m4a");
        meeting = new MeetingRecording(); meeting.setProjectId(project); meeting.setCreatedBy(LAWYER); meeting.setTitle("访谈");
        meeting.setAudioFileId(audio.getId()); meeting.setStatus(MeetingRecording.STATUS_TRANSCRIBED);
        meeting.setTranscriptJson("[{\"speaker\":\"1\",\"start\":1,\"end\":2,\"text\":\"林青\"}]");
        meeting = meetings.saveAndFlush(meeting);
        MeetingTranscriptAttempt attempt = MeetingTranscriptAttempt.start(meeting, "platform", null);
        ReflectionTestUtils.setField(attempt, "delivery", MeetingTranscriptAttempt.ACCEPTED);
        ReflectionTestUtils.setField(attempt, "termsJson", "[{\"id\":\"t\",\"text\":\"林青\",\"source\":\"MATERIAL\",\"fileId\":" + material.getId()
                + ",\"sourceVersion\":\"v\",\"start\":0,\"end\":2,\"enteredBy\":1,\"excluded\":false}]");
        meeting.setTranscriptAttemptId(attempts.saveAndFlush(attempt).getAttemptId());
        meeting = meetings.saveAndFlush(meeting);
    }
    @AfterEach void restore() { ProjectFileAccessService.decideSources(before); }

    long project() {
        Project p = new Project(); p.setName("合成案卷"); p.setProjectType("LITIGATION"); p.setListedCompanyName("甲"); p.setTargetCompanyName("乙");
        p.setUserId(LAWYER); return projects.saveAndFlush(p).getId();
    }
    ProjectFile file(long projectId, String name) {
        ProjectFile f = new ProjectFile(); f.setProjectId(projectId); f.setUserId(LAWYER); f.setName(name); f.setIsFolder(false); f.setIsDeleted(false);
        f.setSortOrder(0); f.setCreatedAt(LocalDateTime.now()); f.setUpdatedAt(LocalDateTime.now()); return files.saveAndFlush(f);
    }
    TransactionTemplate tx() { return new TransactionTemplate(transactions); }
    ProjectFile now(ProjectFile file) { return files.findById(file.getId()).orElseThrow(); }
    ProjectFile export() { return tx().execute(s -> recordings.exportTranscript(meeting.getId(), LAWYER).file()); }
    void keepFromAi(ProjectFile file) { tx().executeWithoutResult(s -> access.setAiBlocked(now(file), LAWYER, true, null)); }

    /** The first does its work and stays open while the second starts; then both finish. */
    void atOnce(Runnable first, Runnable second) throws Exception {
        CountDownLatch written = new CountDownLatch(1), secondDone = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> one = pool.submit(() -> tx().executeWithoutResult(s -> {
                first.run(); written.countDown();
                try { secondDone.await(700, TimeUnit.MILLISECONDS); } catch (InterruptedException e) { throw new IllegalStateException(e); }
            }));
            Future<?> two = pool.submit(() -> {
                assertTrue(written.await(10, TimeUnit.SECONDS));
                tx().executeWithoutResult(s -> second.run());
                secondDone.countDown(); return null;
            });
            one.get(20, TimeUnit.SECONDS); two.get(20, TimeUnit.SECONDS);
        } finally { pool.shutdownNow(); }
    }

    @Test void anExportAndAMarkAtTheSameMomentLeaveNoOpenExport() throws Exception {
        for (ProjectFile source : List.of(material, audio)) {
            for (boolean exportFirst : new boolean[]{true, false}) {
                ProjectFile[] made = new ProjectFile[1];
                Runnable export = () -> made[0] = recordings.exportTranscript(meeting.getId(), LAWYER).file();
                Runnable mark = () -> access.setAiBlocked(now(source), LAWYER, true, null);
                if (exportFirst) atOnce(export, mark); else atOnce(mark, export);
                String which = source.getName() + (exportFirst ? ", export first" : ", mark first");
                assertEquals(Boolean.TRUE, now(made[0]).getAiBlocked(), which);
                assertFalse(ProjectFileAccessService.canAiRead(now(made[0])), which);
                tx().executeWithoutResult(s -> access.setAiBlocked(now(source), LAWYER, false, null));
            }
        }
    }

    @Test void whatWasWrittenDownIsReadBackAndFoundAgain() {
        ProjectFile made = now(export());
        assertEquals(meeting.getTranscriptAttemptId(), made.getTranscriptSources());
        assertEquals(String.valueOf(audio.getId()), made.getTranscriptRecordings());
        assertTrue(ProjectFileAccessService.canAiRead(made));
        assertTrue(files.findMadeFromTranscripts(project).stream().anyMatch(f -> f.getId().equals(made.getId())));
        assertTrue(files.findMadeFromTranscriptsByUid(made.getUid()).stream().anyMatch(f -> f.getId().equals(made.getId())));
        assertTrue(access.aiBlockedFiles(project).isEmpty());
        files.updateAiBlock(material.getId(), true, LocalDateTime.now(), null, null, false); // nothing is written on the export
        assertNull(now(made).getAiBlocked());
        assertTrue(access.aiBlockedFiles(project).stream().anyMatch(f -> f.getId().equals(made.getId())));
    }

    @Test void aRecordingDeletedForGoodLeavesItsTranscriptsAsTheyWere() {
        long other = project();
        ProjectFile open = export(), copy = file(other, "副本.docx"), unrelated = file(other, "无关.docx");
        tx().executeWithoutResult(s -> ProjectFileAccessService.inheritAiBlock(files, now(copy), now(open)));
        files.updateTranscriptSources(unrelated.getId(), null, "9" + audio.getId() + "," + audio.getId() + "9");
        files.updateAiBlock(audio.getId(), true, LocalDateTime.now(), null, null, false);
        purge(audio);
        assertEquals(Boolean.TRUE, now(open).getAiBlocked()); assertEquals(Boolean.TRUE, now(copy).getAiBlocked());
        assertNotNull(now(copy).getAiBlockedAt()); assertNull(now(unrelated).getAiBlocked());
        MeetingRecording left = meetings.findById(meeting.getId()).orElseThrow();
        assertNotNull(ProjectFileAccessService.aiRefusalOfTranscript(access, left), "the transcript in the meeting");
        assertFalse(ProjectFileAccessService.canAiRead(now(export())), "exported after the recording was gone");
        tx().executeWithoutResult(s -> access.setAiBlocked(now(open), LAWYER, false, null));
        assertTrue(ProjectFileAccessService.canAiRead(now(open)), "a lawyer may still open the text itself");
    }

    @Test void aRecordingTheAiCouldReadIsDeletedWithoutClosingAnything() {
        ProjectFile open = export(); purge(audio);
        assertNull(now(open).getAiBlocked()); assertTrue(ProjectFileAccessService.canAiRead(now(open)));
        assertNull(ProjectFileAccessService.aiRefusalOfTranscript(access, meetings.findById(meeting.getId()).orElseThrow()));
        assertTrue(ProjectFileAccessService.canAiRead(now(export())));
    }

    void purge(ProjectFile file) {
        tx().executeWithoutResult(s -> { ProjectFileAccessService.beforePurge(now(file), files); files.deleteById(file.getId()); });
    }
}
