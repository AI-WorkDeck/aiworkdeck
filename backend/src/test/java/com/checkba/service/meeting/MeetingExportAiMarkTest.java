// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.meeting;

import com.checkba.model.entity.*;
import com.checkba.repository.*;
import com.checkba.service.*;
import com.checkba.storage.*;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** dev-board#2801: what is written from a marked recording is marked as well. */
class MeetingExportAiMarkTest {
    @Test
    void exportsFollowTheMarkOfTheRecording() throws Exception {
        MeetingRecordingRepository meetings = mock(MeetingRecordingRepository.class);
        ProjectFileRepository files = mock(ProjectFileRepository.class);
        ProjectFileService service = mock(ProjectFileService.class);
        StorageServiceFactory factory = mock(StorageServiceFactory.class);
        StorageService storage = mock(StorageService.class);
        when(factory.getStorageService()).thenReturn(storage);
        ProjectFile audio = new ProjectFile();
        audio.setId(50L); audio.setProjectId(1L); audio.setName("a.m4a"); audio.setAiBlocked(true);
        when(files.findById(50L)).thenReturn(Optional.of(audio));
        ProjectFile folder = new ProjectFile(); folder.setId(100L); folder.setName("f"); folder.setIsFolder(true);
        when(service.ensureFolderPath(anyLong(), anyLong(), any())).thenReturn(folder);
        when(service.createFile(anyLong(), any(), anyString(), anyString(), anyLong(), any(), any(), anyLong(),
                any(ProjectFileService.ConflictPolicy.class))).thenAnswer(i -> {
            ProjectFile f = new ProjectFile(); f.setId(200L); f.setName(i.getArgument(2)); f.setFilePath("p/x.docx"); return f; });
        MeetingRecording m = new MeetingRecording();
        m.setId(9L); m.setProjectId(1L); m.setTitle("t"); m.setAudioFileId(50L);
        m.setStatus(MeetingRecording.STATUS_TRANSCRIBED);
        m.setTranscriptJson("[{\"speaker\":\"1\",\"start\":1,\"end\":2,\"text\":\"secret\"}]");
        when(meetings.findById(9L)).thenReturn(Optional.of(m));
        MeetingRecordingService recordings = new MeetingRecordingService(meetings, files, service, factory);
        assertFalse(ProjectFileAccessService.canAiRead(recordings.exportTranscript(9L, 7L).file()), "transcript");
        assertFalse(ProjectFileAccessService.canAiRead(recordings.saveInterviewDocx(m, 7L, "Q\nA")), "interview record");
        verify(files, times(2)).updateAiBlock(eq(200L), eq(true), any(), any(), any(), eq(false));

        audio.setAiBlocked(false);
        assertTrue(ProjectFileAccessService.canAiRead(recordings.exportTranscript(9L, 7L).file()));
        assertTrue(ProjectFileAccessService.canAiRead(recordings.saveInterviewDocx(m, 7L, "Q\nA")));
    }

    @Test
    void theInterviewRecordCarriesTheAigcRecordAndTheTranscriptDoesNot(@org.junit.jupiter.api.io.TempDir java.nio.file.Path home) throws Exception {
        // dev-board#3049: the AI writes the interview record; the transcript is what was said
        MeetingRecordingRepository meetings = mock(MeetingRecordingRepository.class);
        ProjectFileService service = mock(ProjectFileService.class);
        StorageServiceFactory factory = mock(StorageServiceFactory.class);
        StorageService storage = mock(StorageService.class);
        when(factory.getStorageService()).thenReturn(storage);
        List<byte[]> saved = new ArrayList<>();
        when(storage.save(anyString(), any())).thenAnswer(i -> { saved.add(i.getArgument(1, java.io.InputStream.class).readAllBytes()); return "p/x.docx"; });
        ProjectFile folder = new ProjectFile(); folder.setId(100L); folder.setName("f"); folder.setIsFolder(true);
        when(service.ensureFolderPath(anyLong(), anyLong(), any())).thenReturn(folder);
        when(service.createFile(anyLong(), any(), anyString(), anyString(), anyLong(), any(), any(), anyLong(),
                any(ProjectFileService.ConflictPolicy.class))).thenAnswer(i -> {
            ProjectFile f = new ProjectFile(); f.setId(200L); f.setName(i.getArgument(2)); f.setFilePath("p/x.docx"); return f; });
        MeetingRecording m = new MeetingRecording();
        m.setId(9L); m.setProjectId(1L); m.setTitle("t"); m.setStatus(MeetingRecording.STATUS_TRANSCRIBED);
        m.setTranscriptJson("[{\"speaker\":\"1\",\"start\":1,\"end\":2,\"text\":\"said\"}]");
        when(meetings.findById(9L)).thenReturn(Optional.of(m));
        MeetingRecordingService recordings = new MeetingRecordingService(meetings, mock(ProjectFileRepository.class), service, factory);
        recordings.setAigcLabelsForTest(com.checkba.service.aigc.AigcTestLabels.mainland(home, true));

        recordings.saveInterviewDocx(m, 7L, "Q\nA");
        recordings.exportTranscript(9L, 7L);
        assertEquals(2, saved.size());
        assertEquals(7L, com.checkba.service.aigc.AigcTestLabels.entryOf(saved.get(0), "docx", home, "meeting-9").userId());
        assertNull(com.checkba.service.aigc.AigcTestLabels.record(saved.get(1), "docx"));
    }
}
