// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.bidleads;

import java.util.List;

/**
 * Non-secret connection and capability status for bid-lead adapters.
 */
public record BidLeadStatus(
        boolean available,
        String mode,
        String provider,
        String presetId,
        boolean configured,
        boolean enabled,
        boolean tested,
        boolean platformGatewayEnabled,
        List<String> tools,
        String message,
        String connectionRevision
) {
    public BidLeadStatus {
        tools = tools == null ? List.of() : List.copyOf(tools);
        connectionRevision = connectionRevision == null ? "" : connectionRevision;
    }

    /** Backwards-compatible constructor omitting connectionRevision. */
    public BidLeadStatus(
            boolean available,
            String mode,
            String provider,
            String presetId,
            boolean configured,
            boolean enabled,
            boolean tested,
            boolean platformGatewayEnabled,
            List<String> tools,
            String message) {
        this(available, mode, provider, presetId, configured, enabled, tested, platformGatewayEnabled, tools, message, "");
    }
}
