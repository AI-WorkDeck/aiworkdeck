// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.bidleads;

import java.util.List;

/**
 * Normalized search result returned by {@link BidLeadAdapter#search}.
 */
public record BidLeadSearchResult(
        List<LeadRecord> leads,
        Integer total,
        String nextCursor,
        String summary,
        String provider,
        boolean rawFallback
) {
    public BidLeadSearchResult {
        leads = leads == null ? List.of() : List.copyOf(leads);
    }
}
