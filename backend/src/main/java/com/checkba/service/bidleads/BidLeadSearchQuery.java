// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.bidleads;

import java.util.List;

/**
 * Typed query for searching bid/tender leads across adapters.
 */
public record BidLeadSearchQuery(
        List<String> keywords,
        List<String> regions,
        String beginDate,
        String endDate,
        List<String> infoTypes,
        List<String> procurementMethods,
        List<String> procurementTypes,
        List<String> industries,
        Double budgetMin,
        Double budgetMax,
        String cursor,
        Integer limit
) {
    public BidLeadSearchQuery {
        keywords = keywords == null ? List.of() : List.copyOf(keywords);
        regions = regions == null ? List.of() : List.copyOf(regions);
        infoTypes = infoTypes == null ? List.of() : List.copyOf(infoTypes);
        procurementMethods = procurementMethods == null ? List.of() : List.copyOf(procurementMethods);
        procurementTypes = procurementTypes == null ? List.of() : List.copyOf(procurementTypes);
        industries = industries == null ? List.of() : List.copyOf(industries);
    }
}
