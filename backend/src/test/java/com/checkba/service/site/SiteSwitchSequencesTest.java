// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.site;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Switching the site while an operator has fixed the account address. The expected file was recorded with the code of
 * v0.97.2; this test cannot write it. In one session everything is as it was. After a restart 0.97.2 showed one site and
 * used the account of the other, with no way back; that state must not come up any more.
 */
class SiteSwitchSequencesTest {

    private static final String CN = "https://www.aiworkdeck.com", INTL = "https://www.workdeck.ai";

    @TempDir
    Path home;

    @Test
    void switchingInOneSessionIsAsIn0972() throws Exception {
        Map<String, Map<String, String>> expected = new ObjectMapper().readValue(
                Path.of("src/test/resources/brand/site-switches.json").toFile(), new TypeReference<>() { });
        expected.keySet().removeIf(order -> order.matches(".*[ic]r.*")); // a switch, then a restart: the next test
        // One deliberate difference: with the account on a server the brand does not know, what has no address of its own is off
        int off = 0;
        for (Map<String, String> state : expected.values()) {
            if (!state.get("account").equals("http://localhost:3000")) continue;
            off++;
            for (String service : new String[]{"relay", "feedback", "plugins", "skills", "revoked"}) state.put(service, "");
            state.put("case library", "null"); // not there at all
            state.put("packs", "[]");
        }
        assertEquals(14, off);
        assertEquals(expected, new TreeMap<>(current(List.of("i", "ic", "ici", "c", "ci", "cic", "r"))));
    }

    /** i and c: switch, r: restart, in every order: site, account and services belong together, and the way back is open. */
    @Test
    void noOrderOfSwitchingAndRestartingLeavesAHalfSwitch() throws Exception {
        Map<String, Map<String, String>> plain = Map.of("cn", SiteProbe.start(home, "desktop", "cn", Map.of()).addresses(),
                "intl", SiteProbe.start(home, "desktop", "intl", Map.of()).addresses());
        List<String> wrong = new ArrayList<>();
        int checked = 0;
        for (Map<String, String> variables : fixed()) {
            for (String site : new String[]{"cn", "intl"}) {
                if (!SiteProbe.start(home, "desktop", site, variables).sites.multiSite()) continue; // fixed to one address from the start
                for (int n = 0; n < 243; n++) {
                    SiteProbe app = SiteProbe.start(home, "desktop", site, variables);
                    String now = app.sites.currentSite(), order = "";
                    for (int i = 0, rest = n; i < 5; i++, rest /= 3) {
                        char step = "icr".charAt(rest % 3);
                        order += step;
                        boolean refused = false;
                        if (step == 'r') {
                            app = app.restart();
                        } else {
                            now = step == 'i' ? "intl" : "cn";
                            refused = !app.switchTo(now);
                        }
                        checked++;
                        Map<String, String> state = app.addresses();
                        if (refused || !app.sites.multiSite() || !state.equals(plain.get(now))) {
                            wrong.add(variables + ", started on " + site + ", " + order + ": " + (refused ? "refused, " : "") + state);
                            break;
                        }
                    }
                }
            }
        }
        assertTrue(checked > 5000, "checked " + checked);
        assertEquals("", String.join("\n", wrong.subList(0, Math.min(5, wrong.size()))));
    }

    static List<Map<String, String>> fixed() {
        Map<String, String> both = new TreeMap<>(Map.of("AI_ACCOUNT_BASE_URL", INTL, "AI_ACCOUNT_RESOLVED_SITE", "intl"));
        return List.of(Map.of(), Map.of("AI_ACCOUNT_BASE_URL", CN), Map.of("AI_ACCOUNT_BASE_URL", INTL), Map.of("AI_ACCOUNT_BASE_URL", "https://workdeck.ai"),
                Map.of("AI_ACCOUNT_BASE_URL", "http://localhost:3000"), Map.of("AI_ACCOUNT_RESOLVED_SITE", "intl"), both);
    }

    /** i and c: switch to that site, r: restart. */
    private Map<String, Map<String, String>> current(List<String> orders) throws Exception {
        Map<String, Map<String, String>> out = new TreeMap<>();
        for (Map<String, String> variables : fixed()) {
            for (String site : new String[]{"cn", "intl"}) {
                for (String order : orders) {
                    SiteProbe app = SiteProbe.start(home, "desktop", site, variables);
                    StringBuilder refused = new StringBuilder();
                    for (char step : order.toCharArray()) {
                        if (step == 'r') app = app.restart();
                        else if (!app.switchTo(step == 'i' ? "intl" : "cn")) refused.append(step);
                    }
                    Map<String, String> state = app.addresses();
                    state.remove("statistics"); // 0.97.2 pauses them until the restart
                    state.put("refused", refused.toString());
                    state.put("can switch", String.valueOf(app.sites.multiSite()));
                    out.put(variables + ", started on " + site + ", " + order, state);
                }
            }
        }
        return out;
    }
}
