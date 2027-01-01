// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.meeting;

import com.checkba.repository.MeetingRecordingRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Delayed, bounded, keyset backfill. No startup full-table update or long migration transaction. */
@Component
@RequiredArgsConstructor
@Slf4j
public class MeetingOriginalBackfill {
    private final MeetingRecordingRepository meetings;
    private long afterId;

    @Scheduled(initialDelay = 60000, fixedDelay = 60000)
    public synchronized void tick() {
        var ids = meetings.originalBackfillPage(afterId, PageRequest.of(0, 25));
        if (ids.isEmpty()) { afterId = 0; return; }
        for (Long id : ids) {
            try { meetings.preserveLegacy(id); afterId = id; }
            catch (RuntimeException e) {
                log.warn("Transcript original backfill deferred ({})", e.getClass().getSimpleName());
                return; // retry next tick; previous rows committed separately
            }
        }
    }
}
