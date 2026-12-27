// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.meeting;

import com.checkba.model.entity.*;
import com.checkba.repository.*;
import com.checkba.service.*;
import com.checkba.storage.*;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ReviewTranscriptTest {
    @Test
    void transcriptOfAMarkedRecordingIsKeptToo() throws Exception {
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
        ProjectFile out = new MeetingRecordingService(meetings, files, service, factory).exportTranscript(9L, 7L).file();
        assertFalse(ProjectFileAccessService.canAiRead(out), "[review] AI may read the transcript of a marked recording");
    }
}
