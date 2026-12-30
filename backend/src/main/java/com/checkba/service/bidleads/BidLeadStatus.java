// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.bidleads;

/**
 * Non-secret platform-gateway availability and dynamic pricing status for bid leads.
 * {@code priceHint} is the price of one search, {@code detailPriceHint} of one announcement text; empty = not known, no paid call.
 */
public record BidLeadStatus(
        boolean available,
        String mode,
        String provider,
        boolean signedIn,
        boolean platformGatewayEnabled,
        String priceHint,
        String message,
        String connectionRevision,
        String detailPriceHint
) {
    public BidLeadStatus {
        mode = mode == null ? "unavailable" : mode;
        provider = provider == null ? "" : provider;
        priceHint = priceHint == null ? "" : priceHint;
        message = message == null ? "" : message;
        connectionRevision = connectionRevision == null ? "" : connectionRevision;
        detailPriceHint = detailPriceHint == null ? "" : detailPriceHint;
    }
}
