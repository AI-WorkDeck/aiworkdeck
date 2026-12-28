// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.bidleads;

import java.util.List;

/**
 * Typed query aligned with the live {@code qichacha/search_tenders} 14-field contract (Phase 0B verified).
 *
 * <p>Live Qichacha {@code search_tenders} returns the top 20 matches with no {@code cursor} or {@code limit};
 * {@code userRequest} is intentionally omitted for privacy minimization.
 */
public record BidLeadSearchQuery(
        List<String> keywords,
        List<String> regions,
        String beginDate,
        String endDate,
        List<String> infoTypes,
        List<String> bidStatuses,
        List<String> procurementMethods,
        List<String> procurementTypes,
        List<String> industries,
        Double budgetMin,
        Double budgetMax,
        Double winningAmountMin,
        Double winningAmountMax,
        Boolean smartSort
) {
    public BidLeadSearchQuery {
        keywords = keywords == null ? List.of() : List.copyOf(keywords);
        regions = regions == null ? List.of() : List.copyOf(regions);
        infoTypes = infoTypes == null ? List.of() : List.copyOf(infoTypes);
        bidStatuses = bidStatuses == null ? List.of() : List.copyOf(bidStatuses);
        procurementMethods = procurementMethods == null ? List.of() : List.copyOf(procurementMethods);
        procurementTypes = procurementTypes == null ? List.of() : List.copyOf(procurementTypes);
        industries = industries == null ? List.of() : List.copyOf(industries);
    }
}
