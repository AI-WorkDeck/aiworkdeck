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
import org.junit.jupiter.api.AfterEach;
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
    ProjectFileAccessService before;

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
        when(files.findMadeFromTranscripts(10L)).thenAnswer(i -> rows.values().stream().filter(f -> f.getProjectId() == 10L
                && (f.getTranscriptSources() != null || f.getTranscriptRecordings() != null)).toList());
        before = ProjectFileAccessService.decideSources(access);
        material = file(1, "名单.docx"); audio = file(2, "会议.m4a"); export = file(3, "转写稿.docx");
        meeting.setId(20L); meeting.setProjectId(10L); meeting.setAudioFileId(2L);
        ReflectionTestUtils.setField(meeting, "transcriptAttemptId", "a1");
        when(meetings.findByProjectIdAndAudioFileIdOrderByCreatedAtDesc(10L, 2L)).thenReturn(List.of(meeting));
        attempt("a1", MeetingTranscriptAttempt.ACCEPTED, fromMaterial(1));
        export.setTranscriptSources("a1");
    }

    @AfterEach void restore() { ProjectFileAccessService.decideSources(before); }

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
        verify(files).updateTranscriptSources(5L, "a0,a1", null);
        ProjectFileAccessService.inheritAiBlock(files, zip, export, material);
        verify(files, times(1)).updateTranscriptSources(any(), any(), any());
        verify(files, never()).updateAiBlock(any(), any(), any(), any(), any(), anyBoolean());
    }

    @Test void aNewExportRemembersItsSourcesOnlyWhenThereAreAny() {
        ProjectFile fresh = file(6, "新稿.docx");
        attempt("a1", MeetingTranscriptAttempt.NOT_SENT, fromMaterial(1)); access.recordTranscriptSources(fresh, meeting);
        assertNull(fresh.getTranscriptSources());
        attempt("a1", MeetingTranscriptAttempt.ACCEPTED, fromMaterial(1)); access.recordTranscriptSources(fresh, meeting);
        verify(files).updateTranscriptSources(6L, "a1", "2"); assertNull(fresh.getAiBlocked());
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

    // ---- one check for sharing with clients, also for a chat that takes only shared files ----

    @Test void aSharedFileIsOpenToEveryClientOnlyWhileItsMaterialsAre() {
        material.setClientVisible(true); export.setClientVisible(true); audio.setClientVisible(true);
        assertTrue(access.openToEveryClient(export)); assertTrue(access.openToEveryClient(audio));
        material.setClientVisible(false);
        assertFalse(access.openToEveryClient(export)); assertFalse(access.openToEveryClient(audio));
        material.setUserId(CLIENT); // what one client uploaded for himself is not open to the others
        assertFalse(access.openToEveryClient(export));
        ProjectFile folder = file(30, AiAssistantFiles.FOLDER_NAME); folder.setIsFolder(true);
        ProjectFile plan = file(31, "计划.docx"); plan.setParentId(30L); plan.setClientVisible(true);
        assertFalse(access.openToEveryClient(plan));
    }

    @Test void aRecordingBeingTranscribedAgainCannotBeSharedOnTheOldTranscript() {
        attempt("a1", MeetingTranscriptAttempt.ACCEPTED, "[]"); attempt("a2", MeetingTranscriptAttempt.ACCEPTED, fromMaterial(1));
        audio.setClientVisible(true); assertTrue(access.openToEveryClient(audio));
        meeting.setAttemptId("a2"); meeting.setStatus(MeetingRecording.STATUS_TRANSCRIBING);
        assertFalse(access.openToEveryClient(audio));
        assertThrows(IllegalArgumentException.class, () -> access.setClientVisible(audio, LAWYER, true));
        assertTrue(access.canReadText(audio, CLIENT), "the old transcript, already shared, uses no such name");
    }

    @Test void someoneOutsideTheCaseReadsNoTranscript() {
        assertFalse(access.canReadTranscript(10L, null, 99L)); assertFalse(access.canReadTranscript(10L, "a1", 99L));
        User outsider = new User(); outsider.setId(99L); outsider.setRole("LAWYER");
        when(users.findById(99L)).thenReturn(Optional.of(outsider));
        assertFalse(access.canReadTranscript(10L, null, 99L)); assertFalse(access.canReadTranscript(10L, "a1", 99L));
    }

    // ---- the AI: decided when the file is read, whatever was or was not written down ----

    @Test void theAiReadsAnExportOnlyWhileItMayReadTheMaterials() {
        ProjectFile copy = file(5, "副本.docx"), pdf = file(6, "转写稿.pdf"), zip = file(9, "打包.zip"), elsewhere = file(12, "别的案卷.docx");
        elsewhere.setProjectId(11L);
        for (ProjectFile derived : List.of(copy, pdf, zip, elsewhere)) ProjectFileAccessService.inheritAiBlock(derived, export);
        List<ProjectFile> all = List.of(export, copy, pdf, zip, elsewhere);
        all.forEach(f -> assertTrue(ProjectFileAccessService.canAiRead(f), f.getName()));
        Map<String, Runnable> refused = new java.util.LinkedHashMap<>();
        refused.put("kept from the AI", () -> material.setAiBlocked(true));
        refused.put("in the recycle bin", () -> material.setIsDeleted(true));
        refused.put("in another case now", () -> material.setProjectId(11L));
        refused.put("no longer there", () -> rows.remove(1L));
        refused.put("attempt unknown", () -> when(attempts.findByAttemptId("a1")).thenReturn(Optional.empty()));
        refused.forEach((why, change) -> {
            change.run();
            all.forEach(f -> { assertFalse(ProjectFileAccessService.canAiRead(f), why + ": " + f.getName());
                assertNotNull(access.aiRefusal(f)); });
            assertNotEquals(ProjectFileAccessService.localAiPlaceNotice(), access.aiRefusal(export));
            rows.put(1L, material); material.setAiBlocked(null); material.setIsDeleted(false); material.setProjectId(10L);
            attempt("a1", MeetingTranscriptAttempt.ACCEPTED, fromMaterial(1));
            all.forEach(f -> assertTrue(ProjectFileAccessService.canAiRead(f), why + " no more: " + f.getName()));
        });
        elsewhere.setClientVisible(true); material.setClientVisible(true);
        when(members.hasReadPermission(11L, CLIENT)).thenReturn(true);
        assertFalse(access.canRead(elsewhere, CLIENT), "a client reads no copy whose materials are in another case");
    }

    @Test void theAiReadsNoExportWhenNobodyCanDecide() {
        ProjectFileAccessService.decideSources(null);
        assertFalse(ProjectFileAccessService.canAiRead(export)); assertTrue(ProjectFileAccessService.canAiRead(material));
    }

    @Test void anExportIsNotOpenedToTheAiBeforeItsMaterialAndTheLawyerIsToldWhich() {
        access.setAiBlocked(material, LAWYER, true, null); assertTrue(export.getAiBlocked());
        String why = refusal(() -> access.setAiBlocked(export, LAWYER, false, null));
        assertTrue(why.contains("名单.docx"), why); assertTrue(export.getAiBlocked());
        material.setIsDeleted(true);
        why = refusal(() -> access.setAiBlocked(export, LAWYER, false, null));
        assertTrue(why.contains("名单.docx") && why.contains("回收站"), why);
        rows.remove(1L); why = refusal(() -> access.setAiBlocked(export, LAWYER, false, null));
        assertTrue(why.contains("找不到"), why); rows.put(1L, material); material.setIsDeleted(false);
        access.setAiBlocked(material, LAWYER, false, null);
        assertFalse(access.setAiBlocked(export, LAWYER, false, null).getAiBlocked());
        assertTrue(ProjectFileAccessService.canAiRead(export));
    }

    @Test void aMaterialOfACaseTheLawyerIsNotInIsNotNamed() {
        ProjectFile elsewhere = file(12, "别的案卷.docx"); elsewhere.setProjectId(11L);
        ProjectFileAccessService.inheritAiBlock(elsewhere, export); elsewhere.setAiBlocked(true); material.setAiBlocked(true);
        when(members.hasReadPermission(11L, LAWYER)).thenReturn(true); when(members.hasWritePermission(11L, LAWYER)).thenReturn(true);
        when(members.hasReadPermission(10L, LAWYER)).thenReturn(false);
        String why = refusal(() -> access.setAiBlocked(elsewhere, LAWYER, false, null));
        assertFalse(why.contains("名单"), why); assertTrue(why.contains("另一个案卷"), why);
    }

    String refusal(org.junit.jupiter.api.function.Executable change) {
        return assertThrows(IllegalArgumentException.class, change).getMessage();
    }

    // ---- the recording itself: the AI rule follows it, the client rule does not ----

    @Test void theAiFollowsTheRecordingWheneverItWasMarkedAlsoWithoutAnyMaterial() {
        attempt("a1", MeetingTranscriptAttempt.ACCEPTED, "[]");
        ProjectFile fresh = file(6, "新稿.docx"); access.recordTranscriptSources(fresh, meeting);
        assertEquals("2", fresh.getTranscriptRecordings()); assertNull(fresh.getTranscriptSources());
        ProjectFile old = file(9, "旧转写.docx"); meeting.setTranscriptAttemptId(null); access.recordTranscriptSources(old, meeting);
        assertEquals("2", old.getTranscriptRecordings());
        ProjectFile copy = file(12, "副本.docx"); copy.setProjectId(11L); ProjectFileAccessService.inheritAiBlock(copy, fresh);
        List<ProjectFile> all = List.of(fresh, old, copy);
        all.forEach(f -> assertTrue(ProjectFileAccessService.canAiRead(f), f.getName()));
        access.setAiBlocked(audio, LAWYER, true, null);
        assertTrue(fresh.getAiBlocked()); assertTrue(old.getAiBlocked());
        all.forEach(f -> assertFalse(ProjectFileAccessService.canAiRead(f), f.getName()));
        String why = refusal(() -> access.setAiBlocked(fresh, LAWYER, false, null)); assertTrue(why.contains("会议.m4a"), why);
        access.setAiBlocked(audio, LAWYER, false, null);
        assertTrue(ProjectFileAccessService.canAiRead(copy));
        access.setAiBlocked(fresh, LAWYER, false, null); assertTrue(ProjectFileAccessService.canAiRead(fresh));
        audio.setAiBlocked(true); audio.setIsDeleted(true); // in the recycle bin it is as it was
        assertFalse(ProjectFileAccessService.canAiRead(fresh));
        audio.setAiBlocked(false); assertTrue(ProjectFileAccessService.canAiRead(fresh));
        rows.remove(2L); assertTrue(ProjectFileAccessService.canAiRead(fresh), "deleting a recording the AI could read changes nothing");
    }

    /** A lawyer may give the client the text without the recording; taking the recording back later does not take the text back. */
    @Test void theClientSideDoesNotFollowTheRecording() {
        attempt("a1", MeetingTranscriptAttempt.ACCEPTED, "[]");
        ProjectFile fresh = file(6, "新稿.docx"); access.recordTranscriptSources(fresh, meeting);
        assertNotEquals(Boolean.TRUE, fresh.getClientVisible()); assertFalse(access.canRead(fresh, CLIENT), "an export starts closed");
        audio.setClientVisible(false);
        access.setClientVisible(fresh, LAWYER, true); assertTrue(access.canRead(fresh, CLIENT)); assertFalse(access.canRead(audio, CLIENT));
        access.setClientVisible(audio, LAWYER, true); access.setClientVisible(audio, LAWYER, false);
        assertTrue(access.canRead(fresh, CLIENT));
        audio.setIsDeleted(true); assertTrue(access.canRead(fresh, CLIENT));
        rows.remove(2L); assertTrue(access.canRead(fresh, CLIENT)); assertTrue(access.openToEveryClient(fresh));
        assertTrue(access.readFilterForProject(10L, CLIENT).test(fresh));
    }

    @Test void withoutTheSourceRecordsADependentTranscriptIsRefused() {
        ReflectionTestUtils.setField(access, "transcripts", null);
        material.setClientVisible(true); export.setClientVisible(true); assertFalse(clientReads());
    }

    // ---- what may be sent to a transcription service ----

    @Test void aRecordingIsSentOnlyWhileTheLawyerMayChangeTheCaseAndTheAiMayHearIt() {
        String unknown = access.sendRefusal(10L, 2L, null);
        assertNull(access.sendRefusal(10L, 2L, LAWYER));
        assertNotNull(access.sendRefusal(10L, 2L, CLIENT), "reading is not enough");
        assertNotNull(unknown, "nobody");

        audio.setIsDeleted(true);
        assertTrue(access.sendRefusal(10L, 2L, LAWYER).contains("回收站"));
        audio.setIsDeleted(false);
        access.setAiBlocked(audio, LAWYER, true, null);
        assertTrue(access.sendRefusal(10L, 2L, LAWYER).contains("不给 AI 看"));
        access.setAiBlocked(audio, LAWYER, false, null);
        assertNull(access.sendRefusal(10L, 2L, LAWYER));

        audio.setProjectId(11L);
        assertTrue(access.sendRefusal(10L, 2L, LAWYER).contains("找不到"), "moved to another case");
        audio.setProjectId(10L);
        assertTrue(access.sendRefusal(10L, 99L, LAWYER).contains("找不到"));
        assertTrue(access.sendRefusal(10L, null, LAWYER).contains("找不到"));

        when(members.hasWritePermission(10L, LAWYER)).thenReturn(false);
        assertTrue(access.sendRefusal(10L, 2L, LAWYER).contains("权限"));
    }

    @Test void whatCannotBeLookedUpIsNotSent() {
        assertNotNull(ProjectFileAccessService.sendRefusal(null, 10L, 2L, LAWYER));
        assertNotNull(ProjectFileAccessService.dictationRefusal(null, 10L, LAWYER));
        when(files.findById(2L)).thenThrow(new IllegalStateException("database away"));
        assertTrue(access.sendRefusal(10L, 2L, LAWYER).contains("无法确认"));
        when(members.hasReadPermission(10L, LAWYER)).thenThrow(new IllegalStateException("database away"));
        assertTrue(access.dictationRefusal(10L, LAWYER).contains("无法确认"));
    }

    @Test void aFolderForTheLocalAiOnlyKeepsRecordingsAndSpeechHere() {
        var held = (ProjectFileAccessService.LocalAiPlaces) ReflectionTestUtils.getField(ProjectFileAccessService.class, "localAiPlaces");
        var places = mock(ProjectFileAccessService.LocalAiPlaces.class);
        ProjectFileAccessService.setLocalAiPlaces(places);
        try {
            assertNull(access.sendRefusal(10L, 2L, LAWYER));
            assertNull(access.dictationRefusal(10L, LAWYER));
            when(places.covers(audio)).thenReturn(true);
            assertTrue(access.sendRefusal(10L, 2L, LAWYER).contains("只用本机 AI"));
            assertNull(access.dictationRefusal(10L, LAWYER), "one folder of the case, not the case");
            when(places.coversProject(10L)).thenReturn(true);
            assertTrue(access.dictationRefusal(10L, LAWYER).contains("只用本机 AI"));
            when(places.covers(audio)).thenThrow(new IllegalStateException("disk away"));
            when(places.coversProject(10L)).thenThrow(new IllegalStateException("disk away"));
            assertNotNull(access.sendRefusal(10L, 2L, LAWYER));
            assertNotNull(access.dictationRefusal(10L, LAWYER));
        } finally {
            if (held == null) ProjectFileAccessService.clearLocalAiPlaces(places); else ProjectFileAccessService.setLocalAiPlaces(held);
        }
    }

    @Test void speechNeedsACaseThisUserIsReallyIn() {
        assertNull(access.dictationRefusal(10L, LAWYER));
        assertTrue(access.dictationRefusal(null, LAWYER).contains("选择案卷"));
        assertTrue(access.dictationRefusal(11L, LAWYER).contains("权限"), "a project number the caller made up");
    }
}
