// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.mobile;

import com.checkba.brand.BrandConfig;
import com.checkba.service.site.SiteProfileService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * The implicit label of AI-generated content, GB 45438-2025 Appendix E: key AIGC, seven string values in the order of
 * the standard. Label "1" means "is AI-generated". The service that generates the content is also its first
 * distributor, so both names and both numbers are the same (note 1 there). The reserved values are optional: empty.
 */
final class AigcLabel {
    /** Width of project_ai_message.aigc_label. */
    private static final int MAX = 1000;
    private static final ObjectMapper JSON = new ObjectMapper();

    private AigcLabel() {}

    /**
     * Name of the service provider for answers of this server, null when none is to be named: the brand names it per
     * site (sites.&lt;id&gt;.legal.aigcProducer). A server whose stated site and account address disagree names nobody.
     */
    static String producer(SiteProfileService sites) {
        if (sites == null) return null;
        String site = sites.statisticsSite(), byAddress = BrandConfig.get().declaredSiteOf(sites.baseUrl());
        if (byAddress != null && !byAddress.equals(site)) return null;
        String name = BrandConfig.get().text("sites." + site + ".legal.aigcProducer");
        return name == null || name.isBlank() ? null : name;
    }

    /** null for an answer without a number: from before the label, or from a server that names no provider. */
    static String of(String producer, String produceId) {
        if (producer == null || produceId == null) return null;
        var root = JSON.createObjectNode();
        root.putObject("AIGC").put("Label", "1")
                .put("ContentProducer", producer).put("ProduceID", produceId).put("ReservedCode1", "")
                .put("ContentPropagator", producer).put("PropagateID", produceId).put("ReservedCode2", "");
        return root.toString();
    }

    /** The label of a message copied from the cloud, null when it is not one that fits. */
    static String received(JsonNode value) {
        if (!value.isTextual() || value.textValue().length() > MAX) return null;
        try {
            JsonNode label = JSON.readTree(value.textValue()).path("AIGC");
            return label.path("Label").isTextual() && label.path("ProduceID").isTextual() ? value.textValue() : null;
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            return null;
        }
    }
}
