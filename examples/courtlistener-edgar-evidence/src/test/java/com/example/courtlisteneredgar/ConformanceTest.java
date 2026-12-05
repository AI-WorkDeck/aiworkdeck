// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.example.courtlisteneredgar;

import com.checkba.plugin.api.evidence.EvidenceProviderConformanceKit;
import com.checkba.plugin.api.evidence.EvidenceQuery;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * conformance 自测（规范 v2.8）：两个 Provider 都跑官方一致性套件，全绿才算过。
 * 另附限速器单测（假时钟，不真睡）。
 */
class ConformanceTest {

    @Test
    void courtListenerConformance() {
        var provider = new CourtListenerProvider(new FixtureTransport(), () -> "test-token", new RateLimiter(0));
        var query = new EvidenceQuery("1", "410 U.S. 113", null, List.of(), Map.of(), 5);
        assertEquals(List.of(), EvidenceProviderConformanceKit.run(provider, query));
    }

    @Test
    void secEdgarConformance() {
        var provider = new SecEdgarProvider(new FixtureTransport(), () -> "Test test@example.com", new RateLimiter(0));
        var query = new EvidenceQuery("1", "revenue", null, List.of(), Map.of(), 5);
        assertEquals(List.of(), EvidenceProviderConformanceKit.run(provider, query));
    }

    @Test
    void rateLimiterSpacesCalls() {
        AtomicLong clock = new AtomicLong(0);
        List<Long> sleeps = new ArrayList<>();
        RateLimiter limiter = new RateLimiter(120, clock::get, millis -> {
            sleeps.add(millis);
            clock.addAndGet(millis * 1_000_000L);
        });
        limiter.acquire(); // 第一次：立即放行
        limiter.acquire(); // 紧接着的第二次：必须等满 120ms
        assertEquals(1, sleeps.size());
        assertTrue(sleeps.get(0) >= 120, "second call must wait the full interval, slept " + sleeps.get(0));
        clock.addAndGet(200_000_000L); // 时间已流逝 200ms
        limiter.acquire(); // 第三次：间隔已过，不再睡
        assertEquals(1, sleeps.size());
    }
}
