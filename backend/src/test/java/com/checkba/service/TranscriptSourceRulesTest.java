// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service;

import com.checkba.model.entity.MeetingRecording;
import com.checkba.model.entity.MeetingTranscriptAttempt;
import com.checkba.model.entity.ProjectFile;
import com.checkba.model.entity.User;
import com.checkba.repository.MeetingRecordingRepository;
import com.checkba.repository.MeetingTranscriptAttemptRepository;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.repository.UserRepository;
import com.checkba.service.meeting.TranscriptSources;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** dev-board#484: a transcript, and every file made from it, is only as open as the materials its names came from. */
class TranscriptSourceRulesTest {
    static final long LAWYER = 7, CLIENT = 8;
    final ProjectMemberService members = mock(ProjectMemberService.class);
    final UserRepository users = mock(UserRepository.class);
    final ProjectFileRepository files = mock(ProjectFileRepository.class);
    final MeetingTranscriptAttemptRepository attempts = mock(MeetingTranscriptAttemptRepository.class);
    final MeetingRecordingRepository meetings = mock(MeetingRecordingRepository.class);
    final ProjectFileAccessService access = new ProjectFileAccessService(members, users, files);
    final Map<Long, ProjectFile> rows = new HashMap<>();
    final MeetingRecording meeting = new MeetingRecording();
    ProjectFile material, audio, export;

    @BeforeEach void setup() {
        ReflectionTestUtils.setField(access, "transcripts", new TranscriptSources(attempts, meetings, new ObjectMapper()));
        for (long id : List.of(LAWYER, CLIENT)) {
            User user = new User(); user.setId(id); user.setRole(id == CLIENT ? "CLIENT" : "LAWYER");
            when(users.findById(id)).thenReturn(Optional.of(user));
            when(members.hasReadPermission(10L, id)).thenReturn(true);
        }
        when(members.hasWritePermission(10L, LAWYER)).thenReturn(true);
        when(files.findById(any())).thenAnswer(i -> Optional.ofNullable(rows.get(i.<Long>getArgument(0))));
        when(files.save(any())).thenAnswer(i -> i.getArgument(0));
        when(files.findByProjectIdAndTranscriptSourcesIsNotNull(10L)).thenAnswer(i ->
                rows.values().stream().filter(f -> f.getTranscriptSources() != null).toList());
        material = file(1, "名单.docx"); audio = file(2, "会议.m4a"); export = file(3, "转写稿.docx");
        meeting.setId(20L); meeting.setProjectId(10L); meeting.setAudioFileId(2L);
        ReflectionTestUtils.setField(meeting, "transcriptAttemptId", "a1");
        when(meetings.findByProjectIdAndAudioFileIdOrderByCreatedAtDesc(10L, 2L)).thenReturn(List.of(meeting));
        attempt("a1", MeetingTranscriptAttempt.ACCEPTED, fromMaterial(1));
        export.setTranscriptSources("a1");
    }

    ProjectFile file(long id, String name) {
        ProjectFile f = new ProjectFile(); f.setId(id); f.setProjectId(10L); f.setUserId(LAWYER); f.setName(name);
        rows.put(id, f); return f;
    }
    static String fromMaterial(long fileId) { return "[" + term("MATERIAL", String.valueOf(fileId)) + "]"; }
    static String term(String source, String fileId) {
        return "{\"id\":\"t\",\"text\":\"林青\",\"source\":\"" + source + "\",\"fileId\":" + fileId
                + ",\"sourceVersion\":\"v\",\"start\":0,\"end\":2,\"enteredBy\":7,\"excluded\":false}";
    }
    void attempt(String id, String delivery, String terms) {
        MeetingTranscriptAttempt a = MeetingTranscriptAttempt.start(meeting, "platform", null);
        ReflectionTestUtils.setField(a, "delivery", delivery); ReflectionTestUtils.setField(a, "termsJson", terms);
        when(attempts.findByAttemptId(id)).thenReturn(Optional.of(a));
    }
    boolean clientReads() {
        boolean one = access.canRead(export, CLIENT);
        assertEquals(one, access.readFilterForProject(10L, CLIENT).test(export), "one file and the list must agree");
        assertEquals(one, access.canReadTranscript(10L, "a1", CLIENT), "the export and the transcript must agree");
        assertTrue(access.canRead(export, LAWYER)); assertTrue(access.canReadTranscript(10L, "a1", LAWYER));
        return one;
    }

    @Test void aFileCannotBeSharedBeforeItsMaterial() {
        for (ProjectFile target : List.of(export, audio)) {
            assertThrows(IllegalArgumentException.class, () -> access.setClientVisible(target, LAWYER, true));
            assertNotEquals(Boolean.TRUE, target.getClientVisible());
        }
        verify(files, never()).save(any());
        access.setClientVisible(material, LAWYER, true);
        access.setClientVisible(audio, LAWYER, true);
        assertTrue(access.setClientVisible(export, LAWYER, true).getClientVisible());
        assertTrue(clientReads());
    }

    @Test void takingTheMaterialBackAlsoClosesWhatWasAlreadyShared() {
        material.setClientVisible(true); export.setClientVisible(true); audio.setClientVisible(true);
        assertTrue(clientReads()); assertTrue(access.canReadText(audio, CLIENT));
        access.setClientVisible(material, LAWYER, false);
        assertFalse(clientReads());
        assertTrue(access.canRead(audio, CLIENT), "the recording itself holds no names from the material");
        assertFalse(access.canReadText(audio, CLIENT)); assertTrue(access.canReadText(audio, LAWYER));
        access.setClientVisible(material, LAWYER, true);
        assertTrue(clientReads());
    }

    @Test void aDeletedPurgedOrMovedMaterialClosesIt() {
        material.setClientVisible(true); export.setClientVisible(true); assertTrue(clientReads());
        material.setIsDeleted(true); assertFalse(clientReads()); material.setIsDeleted(false);
        material.setProjectId(11L); assertFalse(clientReads()); material.setProjectId(10L);
        rows.remove(1L); assertFalse(clientReads());
        assertThrows(IllegalArgumentException.class, () -> access.setClientVisible(export, LAWYER, true));
        access.setClientVisible(export, LAWYER, false); // closing it always works
    }

    @Test void whatCannotBeToldIsRefused() {
        material.setClientVisible(true); export.setClientVisible(true);
        for (String unreadable : List.of("broken", "null", "[null]", "[" + term("MATERIAL", "null") + "]", "[{\"text\":\"林青\"}]")) {
            attempt("a1", MeetingTranscriptAttempt.ACCEPTED, unreadable);
            assertFalse(clientReads(), unreadable);
        }
        when(attempts.findByAttemptId("a1")).thenReturn(Optional.empty());
        assertFalse(clientReads());
        meeting.setProjectId(11L); attempt("a1", MeetingTranscriptAttempt.ACCEPTED, "[]"); meeting.setProjectId(10L);
        assertFalse(clientReads(), "an attempt of another case");
    }

    @Test void onlyMaterialNamesThatMayHaveBeenSentRestrict() {
        export.setClientVisible(true);
        attempt("a1", MeetingTranscriptAttempt.UNCONFIRMED, fromMaterial(1)); assertFalse(clientReads());
        attempt("a1", MeetingTranscriptAttempt.NOT_SENT, fromMaterial(1)); assertTrue(clientReads());
        attempt("a1", MeetingTranscriptAttempt.ACCEPTED, "[" + term("MANUAL", "null") + "," + term("LISTED_COMPANY", "null") + "]");
        assertTrue(clientReads());
        assertTrue(access.canReadTranscript(10L, null, CLIENT), "text from before attempts used no names");
    }

    @Test void aMaterialThatIsItselfAnExportPassesItsOwnSourcesOn() {
        ProjectFile second = file(4, "第二份转写稿.docx"); second.setTranscriptSources("a2"); second.setClientVisible(true);
        attempt("a2", MeetingTranscriptAttempt.ACCEPTED, fromMaterial(3));
        export.setClientVisible(true);
        assertFalse(access.canRead(second, CLIENT));
        material.setClientVisible(true); assertTrue(access.canRead(second, CLIENT));
        attempt("a1", MeetingTranscriptAttempt.ACCEPTED, fromMaterial(4)); // a loop ends
        assertTrue(access.canRead(second, CLIENT));
    }

    @Test void copiesAndArchivesKeepTheSources() {
        ProjectFile copy = new ProjectFile(); copy.setProjectId(10L);
        ProjectFileAccessService.inheritAiBlock(copy, export, material);
        assertEquals("a1", copy.getTranscriptSources()); assertNull(copy.getAiBlocked());
        ProjectFile zip = file(5, "打包.zip"); zip.setTranscriptSources("a0");
        ProjectFileAccessService.inheritAiBlock(files, zip, export);
        verify(files).updateTranscriptSources(5L, "a0,a1");
        ProjectFileAccessService.inheritAiBlock(files, zip, export, material);
        verify(files, times(1)).updateTranscriptSources(any(), any());
        verify(files, never()).updateAiBlock(any(), any(), any(), any(), any(), anyBoolean());
    }

    @Test void aNewExportRemembersItsSourcesOnlyWhenThereAreAny() {
        ProjectFile fresh = file(6, "新稿.docx");
        attempt("a1", MeetingTranscriptAttempt.NOT_SENT, fromMaterial(1)); access.recordTranscriptSources(fresh, meeting);
        assertNull(fresh.getTranscriptSources());
        attempt("a1", MeetingTranscriptAttempt.ACCEPTED, fromMaterial(1)); access.recordTranscriptSources(fresh, meeting);
        verify(files).updateTranscriptSources(6L, "a1"); assertNull(fresh.getAiBlocked());
        material.setAiBlocked(true);
        ProjectFile later = file(7, "更晚.docx"); access.recordTranscriptSources(later, meeting);
        assertTrue(later.getAiBlocked()); verify(files).updateAiBlock(eq(7L), eq(true), any(), any(), any(), eq(false));
        ProjectFile unknown = file(9, "查不清.docx");
        when(attempts.findByAttemptId("a1")).thenReturn(Optional.empty()); access.recordTranscriptSources(unknown, meeting);
        assertEquals("a1", unknown.getTranscriptSources()); assertTrue(unknown.getAiBlocked());
    }

    @Test void theAiIsRefusedATranscriptWhenItsMaterialIsKeptFromIt() {
        assertNull(ProjectFileAccessService.aiRefusalOfTranscript(access, meeting));
        ProjectFile second = file(4, "第二份转写稿.docx"); second.setTranscriptSources("a2");
        attempt("a2", MeetingTranscriptAttempt.ACCEPTED, fromMaterial(3));
        ProjectFile other = file(5, "无关转写稿.docx"); other.setTranscriptSources("a3");
        attempt("a3", MeetingTranscriptAttempt.ACCEPTED, fromMaterial(2));
        access.setAiBlocked(material, LAWYER, true, null);
        assertNotNull(ProjectFileAccessService.aiRefusalOfTranscript(access, meeting));
        assertFalse(ProjectFileAccessService.canAiRead(export)); assertFalse(ProjectFileAccessService.canAiRead(second));
        assertTrue(ProjectFileAccessService.canAiRead(other));
        access.setAiBlocked(material, LAWYER, false, null);
        assertNull(ProjectFileAccessService.aiRefusalOfTranscript(access, meeting));
        assertFalse(ProjectFileAccessService.canAiRead(export), "a lawyer opens the export again, not the program");
        rows.remove(1L); assertNotNull(ProjectFileAccessService.aiRefusalOfTranscript(access, meeting));
        assertNotNull(ProjectFileAccessService.aiRefusalOfTranscript(null, meeting));
    }

    @Test void withoutTheSourceRecordsADependentTranscriptIsRefused() {
        ReflectionTestUtils.setField(access, "transcripts", null);
        material.setClientVisible(true); export.setClientVisible(true); assertFalse(clientReads());
    }
}
