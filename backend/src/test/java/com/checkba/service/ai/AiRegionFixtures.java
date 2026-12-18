// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import java.util.Map;

/** Test helper: a region policy that has seen one key exchange (item 302). */
public final class AiRegionFixtures {
    private AiRegionFixtures() {}

    /** Observed {@code country}; families listed in {@code enabled} are switched on server-side and allowed there. */
    public static AiRegionPolicy observed(String country, String... enabled) {
        AiRegionPolicy p = AiRegionPolicy.withDefaults();
        p.record(null, aiRegion(country, enabled));
        return p;
    }

    public static Map<String, Object> aiRegion(String country, String... enabled) {
        java.util.Set<String> on = java.util.Set.of(enabled);
        Map<String, Object> flags = new java.util.HashMap<>(), verdict = new java.util.HashMap<>();
        for (String f : new String[]{"anthropic", "openai", "google"}) {
            flags.put(f, on.contains(f));
            verdict.put(f, on.contains(f) && country != null && !AiRegionPolicy.NEVER_COUNTRIES.contains(country));
        }
        Map<String, Object> m = new java.util.HashMap<>();
        m.put("country", country);
        m.put("closedWeight", verdict);
        m.put("familiesEnabled", flags);
        m.put("checkedAt", "2026-12-17T00:00:00Z");
        return m;
    }
}
