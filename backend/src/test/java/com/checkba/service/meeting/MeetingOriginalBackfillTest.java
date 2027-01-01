// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.meeting;

import com.checkba.repository.MeetingRecordingRepository;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Pageable;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class MeetingOriginalBackfillTest {
    @Test void boundedPageRetriesFailedRowWithoutSkippingIt() {
        var repo = mock(MeetingRecordingRepository.class);
        when(repo.originalBackfillPage(eq(0L), any())).thenReturn(List.of(1L, 2L, 3L));
        when(repo.originalBackfillPage(eq(1L), any())).thenReturn(List.of(2L, 3L));
        doThrow(new IllegalStateException("synthetic")).doNothing().when(repo).preserveLegacy(2L);
        var job = new MeetingOriginalBackfill(repo); job.tick();
        verify(repo, never()).preserveLegacy(3L);
        job.tick(); verify(repo).preserveLegacy(3L);
        verify(repo).originalBackfillPage(eq(0L), argThat((Pageable page) -> page.getPageSize() == 25));
        verify(repo, times(2)).preserveLegacy(2L);
    }
}
