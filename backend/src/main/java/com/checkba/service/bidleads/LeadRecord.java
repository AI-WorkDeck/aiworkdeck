// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.bidleads;

import java.util.List;

/**
 * Normalized bid/tender lead record (15-field contract shared by BYO-MCP and Platform Gateway adapters).
 */
public record LeadRecord(
        String leadId,
        String title,
        String buyer,
        String agency,
        String region,
        String industry,
        String budget,
        String publishDate,
        String deadline,
        String announcementType,
        String summary,
        String fullText,
        String sourceUrl,
        List<Attachment> attachments,
        String sourceProvider
) {
    public record Attachment(String name, String url) {}
}
