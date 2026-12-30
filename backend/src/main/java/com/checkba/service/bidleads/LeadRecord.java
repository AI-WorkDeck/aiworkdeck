// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.bidleads;

import java.util.List;

/**
 * Normalized bid/tender lead record (15 fields plus the budget unit).
 *
 * @param budgetUnit the unit the data source names for {@code budget} (e.g. {@code 元}); empty when it names none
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
        String sourceProvider,
        String budgetUnit
) {
    public LeadRecord(String leadId, String title, String buyer, String agency, String region, String industry, String budget,
                      String publishDate, String deadline, String announcementType, String summary, String fullText,
                      String sourceUrl, List<Attachment> attachments, String sourceProvider) {
        this(leadId, title, buyer, agency, region, industry, budget, publishDate, deadline, announcementType, summary,
                fullText, sourceUrl, attachments, sourceProvider, "");
    }

    public record Attachment(String name, String url) {}
}
