// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.bidleads;

/**
 * Pluggable data source adapter for bid/tender leads (Phase 1: BYO-MCP, Phase 2: Platform Gateway).
 * Implementations must never leak credentials or silently fall back across billing boundaries.
 */
public interface BidLeadAdapter {

    /** Mode label (v1: "platform-gateway"). */
    String mode();

    /** Stable provider identifier embedded in {@link LeadRecord#sourceProvider()}. */
    String providerId();

    /** Whether this adapter is ready to serve requests for {@code userId}. */
    boolean isAvailable(Long userId);

    /** Search tender/bid announcements. {@code priceShown} is the price text the user has on screen. */
    BidLeadSearchResult search(Long userId, BidLeadSearchQuery query, String priceShown);

    /** Fetch full detail for a single tender/bid announcement. */
    LeadRecord detail(Long userId, String leadId, String priceShown);
}
